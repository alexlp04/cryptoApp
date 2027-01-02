package com.bottrading.strategy.application;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.bottrading.shared.domain.ExchangeSimulado;
import com.bottrading.strategy.application.port.in.StrategyLifecycleUseCase;
import com.bottrading.strategy.application.port.out.ComprobarDatosExternosPort;
import com.bottrading.strategy.application.port.out.InstanciaEstrategiaRepositoryPort;
import com.bottrading.strategy.domain.EstadoEstrategia;
import com.bottrading.strategy.domain.InstanciaEstrategia;
import com.bottrading.shared.exceptions.StrategyExecutionException;
import com.bottrading.shared.exceptions.ValidationException;
import com.bottrading.trading.application.port.in.AccountingUseCase;
import com.bottrading.trading.application.port.in.ProcessSignalUseCase;
import com.bottrading.trading.application.port.in.RealModeUseCase;
import com.bottrading.trading.infrastructure.bridge.StrategyRuntimeCoordinator;

import lombok.extern.slf4j.Slf4j;

/**
 * Servicio de aplicación para gestión del ciclo de vida de estrategias.
 * Orquesta: creación, inicialización, pausa, terminación y liquidación.
 * 
 * Responsabilidad única: operaciones de cambio de estado de estrategias.
 */
@Slf4j
@Service
public class StrategyLifecycleApplicationService implements StrategyLifecycleUseCase {

    private static final String INSTANCIA_ID_NULL_MSG = "instanciaId no puede ser null";

    private final InstanciaEstrategiaRepositoryPort instanciaRepo;
    private final AccountingUseCase accountingService;
    private final ProcessSignalUseCase paperTradingService;
    private final StrategyRuntimeCoordinator runtimeCoordinator;
    private final RealModeUseCase modoReal;
    /**
     * Las transacciones se abren con el template y no con @Transactional: este servicio se llama
     * a sí mismo (this::detenerEstrategia...) y la autoinvocación se salta el proxy, con lo que
     * @Transactional y el lock pesimista no tenían efecto.
     */
    private final TransactionTemplate tx;
    private final ComprobarDatosExternosPort datosExternos;

    public StrategyLifecycleApplicationService(
            InstanciaEstrategiaRepositoryPort instanciaRepo,
            AccountingUseCase accountingService,
            ProcessSignalUseCase paperTradingService,
            StrategyRuntimeCoordinator runtimeCoordinator,
            RealModeUseCase modoReal,
            TransactionTemplate tx,
            ComprobarDatosExternosPort datosExternos) {
        this.instanciaRepo = instanciaRepo;
        this.accountingService = accountingService;
        this.paperTradingService = paperTradingService;
        this.runtimeCoordinator = runtimeCoordinator;
        this.modoReal = modoReal;
        this.tx = tx;
        this.datosExternos = datosExternos;
    }

    /**
     * Crea, persiste y activa financieramente una estrategia. Debe ejecutarse dentro de una
     * transacción (iniciarTradeRT la abre): si la activación falla o ya hay otra igual no queda ni fila ni reserva.
     */
    @SuppressWarnings("java:S107")
    public InstanciaEstrategia crearYActivarEstrategia(
            String nombreEstra, String nombreModelo, String tf, List<String> coins,
            boolean isReal, Long walletId, BigDecimal risk, BigDecimal capital, Long usuarioId,
            ExchangeSimulado exchange) {

        InstanciaEstrategia instancia = InstanciaEstrategia.inicializar(
                nombreEstra, nombreModelo, tf, coins, isReal, walletId, risk, capital);
        instancia.setUsuarioId(usuarioId);
        instancia.setReanudarAlArrancar(true);
        instancia.setExchangeSimulado(exchange);

        instancia = instanciaRepo.save(Objects.requireNonNull(instancia, "Instancia no puede ser null"));
        log.info("Estrategia {} creada con ID {}", nombreEstra, instancia.getId());

        accountingService.activateStrategy(walletId, instancia.getId(), capital);
        // Después de activar: la wallet ya está bloqueada y dos altas iguales pasan por aquí de una en una.
        exigirNoRepetida(instancia);
        return instancia;
    }

    private void exigirNoRepetida(InstanciaEstrategia nueva) {
        for (EstadoEstrategia estado : List.of(EstadoEstrategia.ACTIVA, EstadoEstrategia.DETENIDA)) {
            for (InstanciaEstrategia otra : instanciaRepo.findByWalletAsociadaAndEstado(
                    nueva.getWalletAsociada(), estado)) {
                if (!otra.getId().equals(nueva.getId()) && nueva.operaLoMismoQue(otra)) {
                    throw new ValidationException("Ya hay una estrategia igual sin terminar: la " + otra.getId()
                            + " (" + estado + "). Termínala o usa otra wallet");
                }
            }
        }
    }

    /**
     * Inicia una nueva instancia de estrategia en Tiempo Real.
     * 1. Crea el registro en BBDD y reserva el capital (en una transacción).
     * 2. Lanza el proceso Python FUERA de la transacción para evitar resource leaks.
     */
    @SuppressWarnings("java:S107")
    @Override
    public Long iniciarTradeRT(String nombreEstra, String nombreModelo, String tf, List<String> coins,
            boolean isReal, Long walletId, BigDecimal risk, BigDecimal capital, Long usuarioId,
            ExchangeSimulado exchange) {

        if (isReal) {
            modoReal.validarAlta(capital, coins); // apagado por defecto
        }

        // "X" y "X.py" son el mismo script: se guarda sin extensión para que la comprobación de repetidas los iguale.
        String estrategia = nombreEstra == null ? null : nombreEstra.replaceFirst("\\.py$", "");

        // Antes de reservar fondos: una serie mal escrita dejaría el motor reiniciándose sin parar.
        datosExternos.comprobar(estrategia, coins);

        // READ_COMMITTED: con REPEATABLE READ (MySQL) no se vería la estrategia que otra petición acaba de confirmar.
        TransactionTemplate alta = new TransactionTemplate(Objects.requireNonNull(tx.getTransactionManager()));
        alta.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        InstanciaEstrategia instancia = Objects.requireNonNull(alta.execute(status -> crearYActivarEstrategia(
                estrategia, nombreModelo, tf, coins, isReal, walletId, risk, capital, usuarioId, exchange)));

        lanzarRuntime(instancia, coins);
        return instancia.getId();
    }

    /**
     * Lanza el runtime (si es real, tras comprobar que el exchange cuadra) y, si no arranca, devuelve la
     * estrategia a DETENIDA: dejarla ACTIVA sin proceso la hacía inalcanzable.
     */
    private void lanzarRuntime(InstanciaEstrategia instancia, List<String> symbols) {
        try {
            modoReal.prepararArranque(instancia.getId());
            runtimeCoordinator.ejecutarTradeEnTiempoReal(instancia, symbols);
        } catch (RuntimeException e) {
            log.error("No se pudo lanzar el runtime de la estrategia {}: se deja DETENIDA", instancia.getId(), e);
            cambiarEstado(instancia.getId(), EstadoEstrategia.ACTIVA, EstadoEstrategia.DETENIDA);
            throw e;
        }
        // Un 'stop' o 'term' que llegó mientras se preparaba el arranque no encontró proceso que parar.
        boolean sigueActiva = instanciaRepo.findById(instancia.getId())
                .map(e -> EstadoEstrategia.ACTIVA == e.getEstado())
                .orElse(false);
        if (!sigueActiva) {
            log.info("La estrategia {} dejó de estar ACTIVA mientras arrancaba: se para el proceso", instancia.getId());
            runtimeCoordinator.detenerEstrategia(instancia.getId());
        }
    }

    /** Cambia el estado bajo lock pesimista solo si sigue en el estado esperado. */
    private boolean cambiarEstado(Long instanciaId, EstadoEstrategia desde, EstadoEstrategia hasta) {
        return Boolean.TRUE.equals(tx.execute(status ->
                instanciaRepo.findByIdWithLock(instanciaId)
                        .filter(e -> desde == e.getEstado())
                        .map(e -> {
                            e.setEstado(hasta);
                            instanciaRepo.save(e);
                            return true;
                        })
                        .orElse(false)));
    }

    /**
     * Reanuda una estrategia detenida (PAUSA -> ACTIVA). También reanuda una ACTIVA huérfana
     * (sin runtime vivo).
     */
    @Override
    public void iniciarEstrategiaDetenida(Long instanciaId) {
        Objects.requireNonNull(instanciaId, INSTANCIA_ID_NULL_MSG);
        // Lock + comprobación de estado + cambio en una sola transacción: dos reanudaciones
        // simultáneas ya no pueden lanzar dos procesos para la misma instancia.
        InstanciaEstrategia instancia = tx.execute(status -> {
            Optional<InstanciaEstrategia> opt = instanciaRepo.findByIdWithLock(instanciaId);
            InstanciaEstrategia e = opt.orElseThrow(
                    () -> new ValidationException("Estrategia no encontrada: " + instanciaId));
            boolean activa = EstadoEstrategia.ACTIVA == e.getEstado();
            if (activa && runtimeCoordinator.getIdsEstrategiasActivas().contains(instanciaId)) {
                log.info("La estrategia {} ya está en marcha", instanciaId);
                return null;
            }
            if (!activa && EstadoEstrategia.DETENIDA != e.getEstado()) {
                throw new ValidationException("No se puede iniciar la estrategia " + instanciaId + ": está "
                        + e.getEstado());
            }
            e.setEstado(EstadoEstrategia.ACTIVA);
            e.setReanudarAlArrancar(true);
            return instanciaRepo.save(e);
        });
        if (instancia == null) {
            return;
        }
        lanzarRuntime(instancia, instancia.getSimbolos());
        log.info("Estrategia {} reanudada", instanciaId);
    }

    /**
     * Reanuda todas las estrategias detenidas.
     */
    @Override
    public void iniciarTodasDetenidas() {
        List<InstanciaEstrategia> detenidas = instanciaRepo.findByEstado(EstadoEstrategia.DETENIDA);
        if (detenidas.isEmpty()) {
            log.info("No hay estrategias detenidas.");
            return;
        }
        log.info("Reanudando {} estrategias...", detenidas.size());
        detenidas.forEach(inst -> iniciarEstrategiaDetenida(inst.getId()));
    }

    /**
     * Pausa una estrategia (ACTIVA -> DETENIDA).
     * Los fondos se mantienen en reserva. El proceso se destruye DESPUÉS de confirmar el estado:
     * si el commit fallaba, el proceso ya estaba muerto y la estrategia seguía ACTIVA.
     */
    @Override
    public void detenerEstrategia(Long instanciaId) {
        pausar(instanciaId, false);
    }

    /**
     * Pausa y, si se pausa a mano, quita la marca de reanudación (también a una ya DETENIDA): 'stop' es una orden
     * de no volver a arrancar sola hasta el próximo 'start'. El apagado de la aplicación la conserva.
     */
    private void pausar(Long instanciaId, boolean conservarReanudacion) {
        Objects.requireNonNull(instanciaId, INSTANCIA_ID_NULL_MSG);
        tx.executeWithoutResult(status -> instanciaRepo.findByIdWithLock(instanciaId).ifPresent(e -> {
            boolean pausada = EstadoEstrategia.ACTIVA == e.getEstado();
            boolean desmarcada = !conservarReanudacion && e.isReanudarAlArrancar();
            if (pausada) {
                e.setEstado(EstadoEstrategia.DETENIDA);
            }
            if (desmarcada) {
                e.setReanudarAlArrancar(false);
            }
            if (pausada || desmarcada) {
                instanciaRepo.save(e);
            }
            if (pausada) {
                log.info("Estrategia {} PAUSADA (fondos en reserva)", instanciaId);
            }
        }));
        runtimeCoordinator.detenerEstrategia(instanciaId);
    }

    @Override
    public void pausarPorApagado() {
        Set<Long> ids = idsActivos();
        if (ids.isEmpty()) {
            return;
        }
        log.info("Apagando: pausando {} estrategias; se reanudarán solas al arrancar si está habilitado", ids.size());
        ids.forEach(id -> pausar(id, true));
    }

    @Override
    public void reanudarMarcadas() {
        for (InstanciaEstrategia i : instanciaRepo.findByEstadoAndReanudarAlArrancarTrue(EstadoEstrategia.DETENIDA)) {
            try {
                iniciarEstrategiaDetenida(i.getId());
            } catch (RuntimeException e) { // una estrategia que no arranca no impide reanudar las demás
                log.error("No se pudo reanudar la estrategia {}", i.getId(), e);
            }
        }
    }

    /**
     * Pausa todas las estrategias activas. Parte de la BBDD (fuente de verdad) y del runtime:
     * las ACTIVA huérfanas tras una caída solo estaban en la BBDD y no se podían parar en bloque.
     */
    @Override
    public void detenerTodas() {
        Set<Long> ids = idsActivos();
        if (ids.isEmpty()) {
            log.info("No hay estrategias activas.");
            return;
        }
        log.info("Pausando {} estrategias...", ids.size());
        ids.forEach(this::detenerEstrategia);
    }

    /**
     * Termina una estrategia (cualquier estado -> TERMINADA): cierra a mercado lo que tenga abierto y devuelve los
     * fondos a la billetera. Si no se puede vender, falla: la simulada sigue como estaba y la real queda en pausa.
     */
    @Override
    public void terminarEstrategia(Long instanciaId) {
        Objects.requireNonNull(instanciaId, INSTANCIA_ID_NULL_MSG);
        boolean esReal = instanciaRepo.findById(instanciaId).map(InstanciaEstrategia::isEsReal).orElse(false);
        if (esReal) {
            // Vender en el exchange puede llevar varios intentos: mientras tanto no debe comprar.
            pausar(instanciaId, false);
        }
        paperTradingService.liquidar(instanciaId);
        runtimeCoordinator.detenerEstrategia(instanciaId);
    }

    /**
     * Termina todas las estrategias activas (orden explícita del usuario; el apagado solo pausa).
     */
    @Override
    public void terminarTodas() {
        Set<Long> ids = idsActivos();
        if (ids.isEmpty()) {
            log.info("No hay estrategias activas.");
            return;
        }
        log.info("Terminando {} estrategias...", ids.size());
        ids.forEach(this::terminarEstrategia);
    }

    /**
     * Al arrancar no hay ningún runtime: las instancias que la BBDD da por ACTIVA son huérfanas de
     * una caída o parada brusca. Se pasan a DETENIDA (fondos en reserva) para que se puedan
     * reanudar con 'start' y no figuren como capital en marcha.
     */
    @Override
    public void reconciliarEstadoConRuntime() {
        Set<Long> vivas = runtimeCoordinator.getIdsEstrategiasActivas();
        for (InstanciaEstrategia i : instanciaRepo.findByEstado(EstadoEstrategia.ACTIVA)) {
            if (!vivas.contains(i.getId())
                    && cambiarEstado(i.getId(), EstadoEstrategia.ACTIVA, EstadoEstrategia.DETENIDA)) {
                log.warn("Estrategia {} estaba ACTIVA sin proceso: pasa a DETENIDA", i.getId());
            }
        }
    }

    @Override
    public Set<Long> idsConProceso() {
        return runtimeCoordinator.getIdsEstrategiasActivas();
    }

    @Override
    public Map<Long, List<String>> simbolosSinDatos() {
        return runtimeCoordinator.simbolosSinDatos();
    }

    @Override
    public Map<Long, List<String>> sinExternos() {
        return runtimeCoordinator.sinExternos();
    }

    @Override
    public void iniciarEstrategiaDetenida(Long instanciaId, Long usuarioId) {
        exigirDueno(instanciaId, usuarioId);
        iniciarEstrategiaDetenida(instanciaId);
    }

    @Override
    public void iniciarTodasDetenidas(Long usuarioId) {
        List<InstanciaEstrategia> detenidas =
                instanciaRepo.findByUsuarioIdAndEstado(usuarioId, EstadoEstrategia.DETENIDA);
        if (detenidas.isEmpty()) {
            log.info("No hay estrategias detenidas.");
            return;
        }
        paraCada(ids(detenidas), "iniciar", this::iniciarEstrategiaDetenida);
    }

    @Override
    public void detenerEstrategia(Long instanciaId, Long usuarioId) {
        exigirDueno(instanciaId, usuarioId);
        detenerEstrategia(instanciaId);
    }

    @Override
    public void detenerTodas(Long usuarioId) {
        List<InstanciaEstrategia> activas = instanciaRepo.findByUsuarioIdAndEstado(usuarioId, EstadoEstrategia.ACTIVA);
        paraCada(ids(activas), "pausar", this::detenerEstrategia);
    }

    @Override
    public void terminarEstrategia(Long instanciaId, Long usuarioId) {
        exigirDueno(instanciaId, usuarioId);
        terminarEstrategia(instanciaId);
    }

    /** También las pausadas: pueden tener posiciones abiertas y capital reservado. */
    @Override
    public void terminarTodas(Long usuarioId) {
        List<InstanciaEstrategia> vivas = new ArrayList<>();
        vivas.addAll(instanciaRepo.findByUsuarioIdAndEstado(usuarioId, EstadoEstrategia.ACTIVA));
        vivas.addAll(instanciaRepo.findByUsuarioIdAndEstado(usuarioId, EstadoEstrategia.DETENIDA));
        paraCada(ids(vivas), "terminar", this::terminarEstrategia);
    }

    private static List<Long> ids(List<InstanciaEstrategia> instancias) {
        return instancias.stream().map(InstanciaEstrategia::getId).toList();
    }

    /** Hace la operación con todas aunque alguna falle, y al final dice cuáles fallaron. */
    private static void paraCada(List<Long> ids, String accion, Consumer<Long> operacion) {
        List<String> fallos = new ArrayList<>();
        for (Long id : ids) {
            try {
                operacion.accept(id);
            } catch (RuntimeException e) {
                log.error("No se pudo {} la estrategia {}", accion, id, e);
                fallos.add(id + " (" + e.getMessage() + ")");
            }
        }
        if (!fallos.isEmpty()) {
            throw new StrategyExecutionException("No se pudo " + accion + " " + fallos.size() + " de " + ids.size()
                    + ": " + String.join(", ", fallos));
        }
    }

    private void exigirDueno(Long instanciaId, Long usuarioId) {
        Objects.requireNonNull(instanciaId, INSTANCIA_ID_NULL_MSG);
        boolean esSuya = instanciaRepo.findById(instanciaId)
                .map(e -> Objects.equals(e.getUsuarioId(), usuarioId))
                .orElse(false);
        if (!esSuya) {
            // El mismo mensaje para "no existe" y "es de otro": no revela qué ids existen.
            throw new ValidationException("Estrategia no encontrada: " + instanciaId);
        }
    }

    private Set<Long> idsActivos() {
        Set<Long> ids = new LinkedHashSet<>(runtimeCoordinator.getIdsEstrategiasActivas());
        instanciaRepo.findByEstado(EstadoEstrategia.ACTIVA).forEach(i -> ids.add(i.getId()));
        return ids;
    }
}
