package com.bottrading.trading.infrastructure.bridge;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.springframework.stereotype.Service;

import com.bottrading.shared.exceptions.PythonProcessException;
import com.bottrading.shared.exceptions.SignalProcessingException;
import com.bottrading.strategy.domain.InstanciaEstrategia;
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
    /** Máximo de reinicios consecutivos sin estabilizar antes de abortar. */
    private static final int MAX_CONSECUTIVE_RESTARTS = 5;
    /** Uptime a partir del cual una ejecución se considera estable y resetea el crash-loop. */
    private static final long STABLE_UPTIME_MS = 120_000L;

    /** Margen para que, al apagar, los hilos destruyan el proceso que aún estuvieran arrancando. */
    private static final long SHUTDOWN_WAIT_SECONDS = 5L;

    /** La ejecución registrada de cada estrategia. */
    private final Map<Long, Ejecucion> runtimeThreads = new ConcurrentHashMap<>();

    /**
     * Un lanzamiento de una estrategia: su hilo, su proceso y si se le ha pedido parar. Así una ejecución que se
     * está cerrando no puede tocar lo de la que la sustituye.
     */
    private static final class Ejecucion {
        private volatile Thread hilo;
        private volatile Process proceso;
        private volatile boolean paradaPedida;
    }

    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public StrategyRuntimeCoordinator(
            RealtimeProcessSupervisor processSupervisor,
            SignalProtocolParser signalParser,
            SignalRetryQueueService retryQueueService,
            ProcessSignalUseCase paperTradingService,
            PythonBridgeFacade pythonBridgeFacade,
            PosicionRepositoryPort posicionRepo) {
        this.processSupervisor = processSupervisor;
        this.signalParser = signalParser;
        this.retryQueueService = retryQueueService;
        this.paperTradingService = paperTradingService;
        this.pythonBridgeFacade = pythonBridgeFacade;
        this.posicionRepo = posicionRepo;
    }

    /** Stop y objetivo (como double: msgpack no admite cualquier BigDecimal) de lo abierto en cada símbolo. */
    private Map<String, Map<String, Object>> posicionesAbiertas(InstanciaEstrategia instancia) {
        Map<String, Map<String, Object>> abiertas = new java.util.HashMap<>();
        for (Posicion p : posicionRepo.findByInstanciaAndAbiertaTrue(instancia)) {
            if (p.getStopLoss() != null && p.getTakeProfit() != null) {
                abiertas.put(p.getSimbolo(), Map.of(
                        "stop", p.getStopLoss().doubleValue(), "take_profit", p.getTakeProfit().doubleValue(),
                        "side", p.getLado().name()));
            }
        }
        return abiertas;
    }

    /**
     * Lanza la ejecución en tiempo real de una estrategia en un Virtual Thread.
     */
    public void ejecutarTradeEnTiempoReal(InstanciaEstrategia instancia, List<String> symbols) {
        // compute es atómico por clave: no se lanzan dos procesos para la misma instancia ni puede
        // gestionarCierre (remove) adelantarse al registro del hilo si este termina enseguida.
        runtimeThreads.compute(instancia.getId(), (id, actual) -> {
            if (actual != null) {
                log.warn("La estrategia {} ya tiene un runtime en marcha: no se lanza otro", id);
                return actual;
            }
            log.info("Hilo de ejecución lanzado para estrategia {}", id);
            Ejecucion nueva = new Ejecucion();
            // execute y no submit: al cancelar un Future el ejecutor deja de esperar a su hilo al apagar.
            executor.execute(() -> runEngineRT(nueva, instancia, symbols));
            return nueva;
        });
    }

    /**
     * Supervisor de ejecución 24/7: mantiene la estrategia viva reiniciando el
     * proceso Python con backoff exponencial si cae de forma anómala, hasta que
     * (a) el usuario la detiene, (b) termina limpiamente, o (c) entra en un
     * crash-loop y se supera el máximo de reinicios (se aborta y liquida).
     */
    private void runEngineRT(Ejecucion ejecucion, InstanciaEstrategia instancia, List<String> symbols) {
        ejecucion.hilo = Thread.currentThread();
        Long id = instancia.getId();
        RestartBackoffPolicy backoff = new RestartBackoffPolicy(
                RESTART_BASE_DELAY_MS, RESTART_MAX_DELAY_MS, MAX_CONSECUTIVE_RESTARTS, STABLE_UPTIME_MS);
        boolean abortadoPorCrashLoop = false;

        try {
            while (!ejecucion.paradaPedida && !Thread.currentThread().isInterrupted()) {
                long runStart = System.currentTimeMillis();
                boolean crashed = runOneProcess(ejecucion, instancia, symbols);
                long uptimeMs = System.currentTimeMillis() - runStart;

                if (ejecucion.paradaPedida || Thread.currentThread().isInterrupted()) {
                    break;                      // parada intencional durante la ejecución
                }
                if (!crashed) {
                    break;                      // terminó por sí mismo sin error: no reiniciar en bucle
                }

                long delayMs = backoff.onRunEnded(uptimeMs);
                if (delayMs < 0) {
                    abortadoPorCrashLoop = true;
                    log.error("Estrategia {}: {} reinicios consecutivos sin estabilizar. Abortando y liquidando.",
                            id, backoff.consecutiveRestarts());
                    break;
                }
                log.warn("Reiniciando estrategia {} en {} ms (reinicio consecutivo #{}, uptime previo {} ms)",
                        id, delayMs, backoff.consecutiveRestarts(), uptimeMs);
                if (!dormirInterrumpible(delayMs)) {
                    break;                      // interrumpido durante el backoff
                }
            }
        } finally {
            gestionarCierre(ejecucion, instancia, abortadoPorCrashLoop);
        }
    }

    /**
     * Ejecuta UNA instancia del proceso Python de principio a fin.
     *
     * @return {@code true} si terminó de forma anómala (candidato a reinicio);
     *         {@code false} si terminó limpiamente o por parada solicitada.
     */
    private boolean runOneProcess(Ejecucion ejecucion, InstanciaEstrategia instancia, List<String> symbols) {
        Process process = null;
        Future<?> stderrFuture = null;
        long startTime = System.currentTimeMillis();
        boolean crashed = false;

        try {
            process = processSupervisor.iniciarProcesoPython(instancia);
            ejecucion.proceso = process;
            if (ejecucion.paradaPedida) {
                return false;               // se pidió parar mientras arrancaba: el finally lo destruye
            }

            stderrFuture = iniciarLecturaErroresPython(process, instancia);

            processSupervisor.enviarPayload(process, instancia, symbols, posicionesAbiertas(instancia));

            escucharSalidaPythonConTimeout(process, instancia, startTime);

            if (process.isAlive()) {
                boolean finished = process.waitFor(5, TimeUnit.SECONDS);
                if (!finished) {
                    log.warn("Proceso de estrategia {} aún vivo después de cierre, destruyendo",
                            instancia.getId());
                    processSupervisor.destroyProcessForcibly(process);
                }
            }

            int exitCode = process.exitValue();
            if (exitCode != 0 && !ejecucion.paradaPedida && !Thread.currentThread().isInterrupted()) {
                crashed = true;
                log.warn("Proceso Python de estrategia {} terminó con código {}", instancia.getId(), exitCode);
            }

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Hilo de estrategia {} interrumpido", instancia.getId());
        } catch (Exception e) {
            if (!ejecucion.paradaPedida && !Thread.currentThread().isInterrupted()) {
                crashed = true;
                log.error("Error en motor Python ({}): {}", instancia.getNombreEstrategia(), e.getMessage(), e);
            }
        } finally {
            if (stderrFuture != null) {
                stderrFuture.cancel(true);
            }
            if (process != null) {
                processSupervisor.destroyProcessForcibly(process);
            }
        }
        return crashed;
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
    private void escucharSalidaPythonConTimeout(Process process, InstanciaEstrategia instancia, long startTime)
            throws PythonProcessException {

        RealtimeActivityTracker tracker = new RealtimeActivityTracker(
                startTime, STARTUP_TIMEOUT_MS, INACTIVITY_TIMEOUT_MS);
        Future<?> watchdog = lanzarWatchdogInactividad(process, instancia, tracker);

        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {

            String line;
            while ((line = reader.readLine()) != null) {
                if (Thread.currentThread().isInterrupted()) {
                    break;
                }
                tracker.markActivity(System.currentTimeMillis());
                procesarLineaYSignal(line, instancia);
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
        } finally {
            watchdog.cancel(true);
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
    private void procesarLineaYSignal(String line, InstanciaEstrategia instancia) {
        SignalDTO signal = signalParser.parseLineaLog(line, instancia.getId());
        
        if (signal != null) {
            procesarSignalConReintento(instancia, signal);
        }
    }

    /**
     * Procesa una señal con lógica de reintento.
     */
    private void procesarSignalConReintento(InstanciaEstrategia instancia, SignalDTO signal) {
        try {
            paperTradingService.onSignal(instancia.getId(), signal);
            retryQueueService.resetFailureCount(instancia.getId());
            log.debug("Señal procesada correctamente: {} {}", signal.getAction(), signal.getSymbol());
            
        } catch (Exception e) {
            log.warn("Fallo al procesar señal: {} - Error: {}", 
                     signal.getSymbol(), e.getMessage());
            
            retryQueueService.enqueueFailedSignal(instancia.getId(), signal);
            
            // Verificar si se ha alcanzado el límite de fallos
            if (retryQueueService.incrementAndCheckFailureLimit(instancia.getId())) {
                throw new SignalProcessingException("Demasiados errores de señal. Estrategia detenida.", e);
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
    private void gestionarCierre(Ejecucion ejecucion, InstanciaEstrategia instancia, boolean errorCritico) {
        Long instanciaId = instancia.getId();
        boolean seguiaRegistrada = runtimeThreads.remove(instanciaId, ejecucion);
        if (!seguiaRegistrada && runtimeThreads.containsKey(instanciaId)) {
            return;
        }

        // Procesar las últimas señales en cola
        try {
            retryQueueService.procesarSignalesPendientes(instanciaId, paperTradingService);
        } catch (Exception e) {
            log.warn("Advertencia al procesar cola pendiente: {}", e.getMessage());
        }

        if (errorCritico) {
            try {
                paperTradingService.liquidar(instanciaId);
            } catch (Exception ex) {
                log.error("Fallo al liquidar la estrategia {}: queda sin proceso y con sus posiciones abiertas",
                        instanciaId, ex);
            }
        }

        retryQueueService.cleanup(instanciaId);
    }

    /**
     * Detiene una estrategia específica. Marca la parada como intencional para
     * que el supervisor NO reinicie el proceso.
     */
    public void detenerEstrategia(Long instanciaId) {
        Ejecucion ejecucion = runtimeThreads.remove(instanciaId);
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
        if (runtimeThreads.isEmpty()) {
            return;
        }

        log.info("Deteniendo {} procesos activos...", runtimeThreads.size());
        Set<Long> ids = new HashSet<>(runtimeThreads.keySet());
        ids.forEach(this::detenerEstrategia);
    }

    /**
     * Obtiene los IDs de estrategias activas.
     */
    public Set<Long> getIdsEstrategiasActivas() {
        return new HashSet<>(runtimeThreads.keySet());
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
}
