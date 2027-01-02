package com.bottrading.trading.infrastructure.bridge;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import com.bottrading.external.application.DatosExternosActualizados;
import com.bottrading.external.application.TablaExterna;
import com.bottrading.external.application.port.in.LeerDatosExternosUseCase;
import com.bottrading.shared.exceptions.PythonProcessException;
import com.bottrading.shared.exceptions.SignalProcessingException;
import com.bottrading.strategy.domain.InstanciaEstrategia;
import com.bottrading.trading.application.PosicionCambiada;
import com.bottrading.trading.application.port.out.PosicionRepositoryPort;
import com.bottrading.trading.domain.Posicion;
import com.bottrading.trading.application.port.in.ProcessSignalUseCase;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;

/**
 * Orquestador principal de ejecución de estrategias en tiempo real.
 * Inyecta los supervisores especializados y coordina el flujo end-to-end.
 * 
 * Responsabilidad única: coordinación de lifecycle y streaming de señales.
 */
@Slf4j
@Service
public class StrategyRuntimeCoordinator {

    private final RealtimeProcessSupervisor processSupervisor;
    private final SignalProtocolParser signalParser;
    private final SignalRetryQueueService retryQueueService;
    private final ProcessSignalUseCase paperTradingService;
    private final PythonBridgeFacade pythonBridgeFacade;
    private final PosicionRepositoryPort posicionRepo;
    private final RegistroVigilancia registroVigilancia;
    private final LeerDatosExternosUseCase datosExternos;

    /** Sin salida inicial en este plazo => el proceso no llegó a arrancar. */
    private static final long STARTUP_TIMEOUT_MS = 90_000L;
    /** Silencio máximo tolerado tras arrancar; debe superar el intervalo de heartbeat (15s). */
    private static final long INACTIVITY_TIMEOUT_MS = 60_000L;
    /** Periodo de sondeo del watchdog de inactividad. */
    private static final long WATCHDOG_POLL_MS = 1_000L;

    /** Retraso base del backoff de reinicio de estrategia. */
    private static final long RESTART_BASE_DELAY_MS = 5_000L;
    /** Tope del retraso de reinicio. */
    private static final long RESTART_MAX_DELAY_MS = 300_000L;
    /** Uptime a partir del cual una ejecución se considera estable y reinicia la espera. */
    private static final long STABLE_UPTIME_MS = 120_000L;

    /** Margen para que, al apagar, los hilos destruyan el proceso que aún estuvieran arrancando. */
    private static final long SHUTDOWN_WAIT_SECONDS = 5L;

    /** La ejecución registrada de cada estrategia. */
    private final Map<Long, Ejecucion> ejecuciones = new ConcurrentHashMap<>();

    private long restartBaseDelayMs = RESTART_BASE_DELAY_MS;
    private long restartMaxDelayMs = RESTART_MAX_DELAY_MS;
    private long startupTimeoutMs = STARTUP_TIMEOUT_MS;

    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public StrategyRuntimeCoordinator(
            RealtimeProcessSupervisor processSupervisor,
            SignalProtocolParser signalParser,
            SignalRetryQueueService retryQueueService,
            ProcessSignalUseCase paperTradingService,
            PythonBridgeFacade pythonBridgeFacade,
            PosicionRepositoryPort posicionRepo,
            RegistroVigilancia registroVigilancia,
            LeerDatosExternosUseCase datosExternos) {
        this.processSupervisor = processSupervisor;
        this.signalParser = signalParser;
        this.retryQueueService = retryQueueService;
        this.paperTradingService = paperTradingService;
        this.pythonBridgeFacade = pythonBridgeFacade;
        this.posicionRepo = posicionRepo;
        this.registroVigilancia = registroVigilancia;
        this.datosExternos = datosExternos;
    }

    /** Solo para los tests: las esperas reales llegan a los 5 minutos. */
    void acortarEsperasDeReinicio(long baseDelayMs, long maxDelayMs) {
        this.restartBaseDelayMs = baseDelayMs;
        this.restartMaxDelayMs = maxDelayMs;
    }

    /** Solo para los tests. */
    void acortarPlazoDeArranque(long ms) {
        this.startupTimeoutMs = ms;
    }

    /**
     * Stop y objetivo (como double: msgpack no admite cualquier BigDecimal) de lo abierto en cada símbolo. Lo que ya
     * se está vendiendo cuenta como cerrado: de terminarlo se ocupa Java.
     */
    private Map<String, Map<String, Object>> posicionesAbiertas(InstanciaEstrategia instancia) {
        Map<String, Map<String, Object>> abiertas = new java.util.HashMap<>();
        for (Posicion p : posicionRepo.findByInstanciaAndAbiertaTrue(instancia)) {
            if (p.getStopLoss() != null && p.getTakeProfit() != null && p.getOrdenSalida() == null) {
                abiertas.put(p.getSimbolo(), Map.of(
                        "stop", p.getStopLoss().doubleValue(), "take_profit", p.getTakeProfit().doubleValue(),
                        "side", p.getLado().name()));
            }
        }
        return abiertas;
    }

    /** Cuándo saltó el último stop u objetivo (ms UTC), o nulo si nunca. */
    private Long ultimaSalida(InstanciaEstrategia instancia, String simbolo) {
        // Pedida por stop u objetivo y aún sin vender: ya ha saltado, y es en la vela de ahora.
        boolean saltando = posicionRepo.findByInstanciaAndSimboloAndAbiertaTrue(instancia, simbolo)
                .filter(p -> p.getOrdenSalida() != null && p.getMotivoCierre() != null
                        && p.getMotivoCierre().esProtector())
                .isPresent();
        if (saltando) {
            return Instant.now().toEpochMilli();
        }
        return posicionRepo.ultimaSalidaProtectora(instancia, simbolo)
                .map(p -> p.getFechaCierre().toEpochMilli())
                .orElse(null);
    }

    private Map<String, Long> ultimasSalidas(InstanciaEstrategia instancia, List<String> symbols) {
        Map<String, Long> salidas = new java.util.HashMap<>();
        for (String simbolo : symbols) {
            Long salida = ultimaSalida(instancia, simbolo);
            if (salida != null) {
                salidas.put(simbolo, salida);
            }
        }
        return salidas;
    }

    /**
     * Cuenta al motor en marcha lo que la base de datos dice de una moneda. No lanza: quien publica ya ha hecho lo suyo,
     * y un motor sin avisar lo leerá todo al volver a arrancar.
     */
    @EventListener
    public void avisarAlMotor(PosicionCambiada aviso) {
        Ejecucion ejecucion = ejecuciones.get(aviso.instanciaId());
        if (ejecucion == null) {
            return;
        }
        synchronized (ejecucion) {
            // Sin configurar no hace falta: la configuración leerá la base después de este cambio.
            if (ejecucion.configurado == null || ejecucion.paradaPedida) {
                return;
            }
            enviarAviso(ejecucion, aviso.simbolo());
        }
    }

    private void reintentarAvisos(Ejecucion ejecucion) {
        synchronized (ejecucion) {
            List.copyOf(ejecucion.avisosPendientes).forEach(simbolo -> enviarAviso(ejecucion, simbolo));
        }
    }

    /** Con el bloqueo de la ejecución cogido. Si no se puede leer la base, queda pendiente para el próximo latido. */
    private void enviarAviso(Ejecucion ejecucion, String simbolo) {
        InstanciaEstrategia instancia = ejecucion.instancia;
        Map<String, Object> posicion;
        Long pararonEn;
        try {
            posicion = posicionesAbiertas(instancia).get(simbolo);
            pararonEn = ultimaSalida(instancia, simbolo);
        } catch (Exception e) {
            ejecucion.avisosPendientes.add(simbolo);
            log.warn("Sin base para avisar al motor de la estrategia {} sobre {}; se reintentará: {}",
                    instancia.getId(), simbolo, e.getMessage());
            return;
        }
        ejecucion.avisosPendientes.remove(simbolo);
        try {
            processSupervisor.enviarPosicion(ejecucion.configurado, simbolo, posicion, pararonEn);
        } catch (Exception e) {
            // El proceso se está muriendo: el siguiente arranque ya lleva las posiciones.
            log.warn("No se pudo avisar al motor de la estrategia {} sobre {}: {}", instancia.getId(), simbolo,
                    e.getMessage());
        }
    }

    /**
     * Reenvía a los motores en marcha lo descargado. Cada uno en su hilo: un motor que no lee su stdin no retiene a la
     * descarga ni a los demás (su watchdog acaba matándolo y eso libera la escritura).
     */
    @EventListener
    public void enviarDatosExternos(DatosExternosActualizados aviso) {
        ejecuciones.values().forEach(e -> executor.execute(() -> enviarDatosExternos(e, aviso.desde())));
    }

    private void enviarDatosExternos(Ejecucion ejecucion, LocalDate desde) {
        try {
            TablaExterna externos = datosExternos.leer(ejecucion.simbolos, desde);
            synchronized (ejecucion) {
                // Sin configurar no hace falta: la configuración leerá la base después de esta descarga.
                if (ejecucion.configurado != null && !ejecucion.paradaPedida) {
                    processSupervisor.enviarDatosExternos(ejecucion.configurado, externos);
                }
            }
        } catch (Exception e) {
            // El próximo arranque del motor lo lleva todo.
            log.warn("No se pudieron enviar los datos externos al motor de la estrategia {}: {}",
                    ejecucion.instancia.getId(), e.getMessage());
        }
    }

    /**
     * Lanza la ejecución en tiempo real de una estrategia en un Virtual Thread.
     */
    public void ejecutarTradeEnTiempoReal(InstanciaEstrategia instancia, List<String> symbols) {
        // compute es atómico por clave: no se lanzan dos procesos para la misma instancia ni puede
        // gestionarCierre (remove) adelantarse al registro del hilo si este termina enseguida.
        ejecuciones.compute(instancia.getId(), (id, actual) -> {
            if (actual != null) {
                log.warn("La estrategia {} ya tiene un runtime en marcha: no se lanza otro", id);
                return actual;
            }
            log.info("Hilo de ejecución lanzado para estrategia {}", id);
            registroVigilancia.iniciar(id, symbols);
            Ejecucion nueva = new Ejecucion(instancia, symbols);
            // execute y no submit: al cancelar un Future el ejecutor deja de esperar a su hilo al apagar.
            executor.execute(() -> runEngineRT(nueva, instancia, symbols));
            return nueva;
        });
    }

    /**
     * Supervisor de ejecución 24/7: mantiene la estrategia viva reiniciando el
     * proceso Python con backoff exponencial cada vez que termina sin que se le haya
     * pedido (también con código 0: el motor no tiene un final normal), hasta que
     * el usuario la detiene. Un fallo técnico nunca vende ni termina nada.
     */
    private void runEngineRT(Ejecucion ejecucion, InstanciaEstrategia instancia, List<String> symbols) {
        ejecucion.hilo = Thread.currentThread();
        Long id = instancia.getId();
        RestartBackoffPolicy backoff = new RestartBackoffPolicy(
                restartBaseDelayMs, restartMaxDelayMs, STABLE_UPTIME_MS);

        try {
            while (!ejecucion.paradaPedida && !Thread.currentThread().isInterrupted()) {
                long runStart = System.currentTimeMillis();
                runOneProcess(ejecucion, instancia, symbols);
                long uptimeMs = System.currentTimeMillis() - runStart;

                if (ejecucion.paradaPedida || Thread.currentThread().isInterrupted()) {
                    break;                      // parada intencional durante la ejecución
                }

                long delayMs = backoff.onRunEnded(uptimeMs);
                log.warn("Reiniciando estrategia {} en {} ms (reinicio consecutivo #{}, uptime previo {} ms)",
                        id, delayMs, backoff.consecutiveRestarts(), uptimeMs);
                if (!dormirInterrumpible(delayMs)) {
                    break;                      // interrumpido durante el backoff
                }
            }
        } finally {
            gestionarCierre(ejecucion, instancia);
        }
    }

    /**
     * Ejecuta UNA instancia del proceso Python de principio a fin.
     */
    private void runOneProcess(Ejecucion ejecucion, InstanciaEstrategia instancia, List<String> symbols) {
        Process process = null;
        Future<?> stderrFuture = null;
        Future<?> watchdog = null;
        long startTime = System.currentTimeMillis();

        try {
            process = processSupervisor.iniciarProcesoPython(instancia);
            ejecucion.proceso = process;
            if (ejecucion.paradaPedida) {
                return;                     // se pidió parar mientras arrancaba: el finally lo destruye
            }

            stderrFuture = iniciarLecturaErroresPython(process, instancia);

            // Antes de configurar: la configuración no cabe en el buffer del pipe y un motor que no la lea dejaría la
            // escritura bloqueada para siempre.
            RealtimeActivityTracker tracker = new RealtimeActivityTracker(
                    startTime, startupTimeoutMs, INACTIVITY_TIMEOUT_MS);
            watchdog = lanzarWatchdogInactividad(process, instancia, tracker);

            // Con el mismo bloqueo que los avisos: ninguno se adelanta a la configuración ni se pierde mientras va.
            synchronized (ejecucion) {
                processSupervisor.enviarPayload(process, instancia, symbols, posicionesAbiertas(instancia),
                        registroVigilancia.guardada(instancia.getId()), ultimasSalidas(instancia, symbols),
                        datosExternos.leer(symbols, null));
                ejecucion.configurado = process;
            }

            escucharSalidaPythonConTimeout(ejecucion, process, tracker);

            if (process.isAlive()) {
                boolean finished = process.waitFor(5, TimeUnit.SECONDS);
                if (!finished) {
                    log.warn("Proceso de estrategia {} aún vivo después de cierre, destruyendo",
                            instancia.getId());
                    processSupervisor.destroyProcessForcibly(process);
                }
            }

            int exitCode = process.exitValue();
            if (!ejecucion.paradaPedida && !Thread.currentThread().isInterrupted()) {
                log.warn("Proceso Python de estrategia {} terminó con código {}", instancia.getId(), exitCode);
            }

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Hilo de estrategia {} interrumpido", instancia.getId());
        } catch (Exception | Error e) { // un Error sin capturar dejaría la estrategia sin hilo
            if (!ejecucion.paradaPedida && !Thread.currentThread().isInterrupted()) {
                log.error("Error en motor Python ({}): {}", instancia.getNombreEstrategia(), e.getMessage(), e);
            }
        } finally {
            if (watchdog != null) {
                watchdog.cancel(true);
            }
            if (stderrFuture != null) {
                stderrFuture.cancel(true);
            }
            if (process != null) {
                processSupervisor.destroyProcessForcibly(process);
            }
        }
    }

    private boolean dormirInterrumpible(long ms) {
        try {
            Thread.sleep(ms);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * Lee la salida de Python monitorizando liveness con un watchdog externo.
     */
    private void escucharSalidaPythonConTimeout(Ejecucion ejecucion, Process process, RealtimeActivityTracker tracker)
            throws PythonProcessException {
        InstanciaEstrategia instancia = ejecucion.instancia;

        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {

            String line;
            while ((line = reader.readLine()) != null) {
                if (Thread.currentThread().isInterrupted()) {
                    break;
                }
                tracker.markActivity(System.currentTimeMillis());
                procesarLineaYSignal(line, ejecucion);
            }

            // si el watchdog mató el proceso, reportarlo como timeout, no como cierre normal.
            String reason = tracker.timedOutReason(System.currentTimeMillis());
            if (reason != null) {
                throw new PythonProcessException(
                        "Estrategia " + instancia.getId() + " detenida por watchdog: " + reason);
            }

        } catch (IOException e) {
            String reason = tracker.timedOutReason(System.currentTimeMillis());
            if (reason != null) {
                throw new PythonProcessException(
                        "Estrategia " + instancia.getId() + " detenida por watchdog: " + reason, e);
            }
            throw new PythonProcessException("Error al leer salida del proceso Python: " + e.getMessage(), e);
        }
    }

    /**
     * Lanza un watchdog que destruye el proceso si supera el timeout de arranque
     * o de inactividad, permitiendo detectar procesos Python colgados en 24/7.
     */
    private Future<?> lanzarWatchdogInactividad(
            Process process, InstanciaEstrategia instancia, RealtimeActivityTracker tracker) {
        return executor.submit(() -> {
            try {
                while (process.isAlive() && !Thread.currentThread().isInterrupted()) {
                    Thread.sleep(WATCHDOG_POLL_MS);
                    String reason = tracker.timedOutReason(System.currentTimeMillis());
                    if (reason != null) {
                        log.warn("Watchdog: estrategia {} {} — destruyendo proceso Python",
                                instancia.getId(), reason);
                        processSupervisor.destroyProcessForcibly(process);
                        return;
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    /**
     * Procesa una línea del stdout: puede ser un log o una señal.
     */
    private void procesarLineaYSignal(String line, Ejecucion ejecucion) {
        InstanciaEstrategia instancia = ejecucion.instancia;
        registroVigilancia.anotar(instancia.getId(), signalParser.vigiladaHasta(line));
        signalParser.sinExternos(line)
                .ifPresent(series -> registroVigilancia.anotarSinExternos(instancia.getId(), series));
        SignalDTO signal = signalParser.parseLineaLog(line, instancia.getId());
        
        if (signal != null) {
            procesarSignalConReintento(ejecucion, signal);
        } else if (signalParser.isHeartbeat(line)) {
            reintentarAvisos(ejecucion);
        }
    }

    /**
     * Procesa una señal con lógica de reintento.
     */
    private void procesarSignalConReintento(Ejecucion ejecucion, SignalDTO signal) {
        InstanciaEstrategia instancia = ejecucion.instancia;
        try {
            paperTradingService.onSignal(instancia.getId(), signal);
            registroVigilancia.anotarSenal(instancia.getId(), signal.getSymbol());
            retryQueueService.resetFailureCount(instancia.getId());
            log.debug("Señal procesada correctamente: {} {}", signal.getAction(), signal.getSymbol());
            
        } catch (Exception e) {
            log.warn("Fallo al procesar señal: {} - Error: {}", 
                     signal.getSymbol(), e.getMessage());
            
            retryQueueService.enqueueFailedSignal(instancia.getId(), signal);
            // Una entrada no se reintenta y nadie más avisaría: el motor se quedaría creyendo que está dentro.
            if ("BUY".equals(signal.getAction()) || "SHORT".equals(signal.getAction())) {
                ejecucion.avisosPendientes.add(signal.getSymbol());
            }
            
            // Verificar si se ha alcanzado el límite de fallos
            if (retryQueueService.incrementAndCheckFailureLimit(instancia.getId())) {
                throw new SignalProcessingException("Demasiados errores de señal: se reinicia el motor.", e);
            }
        }
    }

    /**
     * Lee stderr en paralelo para evitar bloqueo del proceso.
     */
    private Future<?> iniciarLecturaErroresPython(Process process, InstanciaEstrategia instancia) {
        return pythonBridgeFacade.drainStderrAsync(
                process,
                line -> log.warn("PYERR [{}]: {}", instancia.getNombreEstrategia(), line));
    }

    /**
     * Gestiona el cierre ordenado de una ejecución. Solo toca lo de la estrategia si no la ha sustituido otra.
     */
    private void gestionarCierre(Ejecucion ejecucion, InstanciaEstrategia instancia) {
        Long instanciaId = instancia.getId();
        boolean seguiaRegistrada = ejecuciones.remove(instanciaId, ejecucion);
        if (!seguiaRegistrada && ejecuciones.containsKey(instanciaId)) {
            return;
        }

        // Procesar las últimas señales en cola
        try {
            retryQueueService.procesarSignalesPendientes(instanciaId, paperTradingService);
        } catch (Exception e) {
            log.warn("Advertencia al procesar cola pendiente: {}", e.getMessage());
        }

        retryQueueService.cleanup(instanciaId);
    }

    /**
     * Detiene una estrategia específica. Marca la parada como intencional para
     * que el supervisor NO reinicie el proceso.
     */
    public void detenerEstrategia(Long instanciaId) {
        // Antes de quitarla: registrada, un start se ignora y no se le puede borrar el iniciar a una ejecución nueva.
        registroVigilancia.olvidar(instanciaId);
        Ejecucion ejecucion = ejecuciones.remove(instanciaId);
        if (ejecucion != null) {
            ejecucion.paradaPedida = true;
            Thread hilo = ejecucion.hilo;
            if (hilo != null) {
                hilo.interrupt();
            }
            // Si aún está arrancando no hay proceso: lo destruye su propio hilo al ver la parada.
            processSupervisor.destroyProcessForcibly(ejecucion.proceso);
        }

        log.info("Recursos liberados para estrategia {}", instanciaId);
    }

    /**
     * Detiene todas las estrategias activas.
     */
    public void detenerTodo() {
        if (ejecuciones.isEmpty()) {
            return;
        }

        log.info("Deteniendo {} procesos activos...", ejecuciones.size());
        Set<Long> ids = new HashSet<>(ejecuciones.keySet());
        ids.forEach(this::detenerEstrategia);
    }

    /**
     * Obtiene los IDs de estrategias activas.
     */
    public Set<Long> getIdsEstrategiasActivas() {
        return new HashSet<>(ejecuciones.keySet());
    }

    /** Monedas de cada estrategia lanzada que llevan demasiado tiempo sin datos. */
    public Map<Long, List<String>> simbolosSinDatos() {
        return registroVigilancia.sinDatos();
    }

    /** Series sin dato válido de cada estrategia lanzada, según su último latido. */
    public Map<Long, List<String>> sinExternos() {
        return registroVigilancia.sinExternos();
    }

    /**
     * Hook de cierre al apagar la aplicación.
     */
    @PreDestroy
    public void apagarSistema() {
        log.info("Apagando coordinador de estrategias...");
        detenerTodo();
        executor.shutdownNow();
        try {
            if (!executor.awaitTermination(SHUTDOWN_WAIT_SECONDS, TimeUnit.SECONDS)) {
                log.warn("Quedan hilos de estrategia sin terminar tras {} s", SHUTDOWN_WAIT_SECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Un lanzamiento de una estrategia: su hilo, su proceso y si se le ha pedido parar. Así una ejecución que se
     * está cerrando no puede tocar lo de la que la sustituye.
     */
    private static final class Ejecucion {
        private final InstanciaEstrategia instancia;
        private final List<String> simbolos;
        /** El proceso que ya tiene su configuración y admite avisos. Protegido por el bloqueo de la ejecución. */
        private Process configurado;
        /** Monedas de las que el motor puede creer algo falso y aún no se le ha podido decir. */
        private final Set<String> avisosPendientes = ConcurrentHashMap.newKeySet();
        private volatile Thread hilo;
        private volatile Process proceso;
        private volatile boolean paradaPedida;

        private Ejecucion(InstanciaEstrategia instancia, List<String> simbolos) {
            this.instancia = instancia;
            this.simbolos = List.copyOf(simbolos);
        }
    }
}
