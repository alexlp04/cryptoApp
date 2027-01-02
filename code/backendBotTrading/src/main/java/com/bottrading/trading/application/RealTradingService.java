package com.bottrading.trading.application;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.bottrading.shared.exceptions.ExchangeException;
import com.bottrading.shared.exceptions.ValidationException;
import com.bottrading.strategy.domain.EstadoEstrategia;
import com.bottrading.strategy.domain.InstanciaEstrategia;
import com.bottrading.strategy.domain.InstanciaEstrategiaRepository;
import com.bottrading.trading.application.port.in.AccountingUseCase;
import com.bottrading.trading.application.port.in.ProcessSignalUseCase;
import com.bottrading.trading.application.port.in.RealModeUseCase;
import com.bottrading.trading.application.port.out.ExchangePort;
import com.bottrading.trading.application.port.out.ExchangePort.Estado;
import com.bottrading.trading.application.port.out.ExchangePort.Orden;
import com.bottrading.trading.application.port.out.PosicionRepositoryPort;
import com.bottrading.trading.domain.Lado;
import com.bottrading.trading.domain.MotivoCierre;
import com.bottrading.trading.domain.Posicion;
import com.bottrading.trading.domain.RiskRules;
import com.bottrading.trading.infrastructure.bridge.ProcessedSignalRegistry;
import com.bottrading.trading.infrastructure.bridge.SignalDTO;

import lombok.extern.slf4j.Slf4j;

/**
 * Ejecuta las señales en el exchange, solo en largo y contra el euro. Mismas reglas de riesgo que la simulación, pero
 * el precio, las unidades y la comisión son los que da el exchange.
 *
 * <p>Una orden puede ejecutarse aunque la respuesta se pierda o la aplicación se caiga. Por eso cada paso se apunta en la
 * posición y se confirma en la base de datos <b>antes</b> de enviar la orden, y {@link #avanzar} sabe continuar desde
 * cualquier punto preguntando al exchange. Lo que se queda a medias lo termina {@link #vigilar}. Nunca se habla con el
 * exchange dentro de una transacción.
 */
@Slf4j
@Service
public class RealTradingService implements ProcessSignalUseCase, RealModeUseCase {

    private static final String EURO = "EUR";
    private static final int SCALE = 8;
    /** El exchange y las cuentas redondean distinto: un céntimo de menos no es dinero que falte. */
    private static final BigDecimal MARGEN_EUROS = new BigDecimal("0.01");
    /** Una compra que el exchange no conoce pasado este tiempo no llegó: es mayor que cualquier espera de red. */
    private static final Duration COMPRA_PERDIDA = Duration.ofMinutes(1);
    private static final int CONSULTAS = 4;
    private static final long ESPERA_MS = 500;

    private final AccountingUseCase accountingService;
    private final InstanciaEstrategiaRepository instanciaRepo;
    private final PosicionRepositoryPort posicionRepo;
    private final ProcessedSignalRegistry signalRegistry;
    private final ExchangePort.Conexion conexion;
    private final TransactionTemplate tx;
    private final ApplicationEventPublisher eventos;
    private final BigDecimal maxEuros;
    private final BigDecimal maxPerdida;

    /** Señales, repaso periódico y órdenes del usuario llegan por hilos distintos: una estrategia, de uno en uno. */
    private final Map<Long, ReentrantLock> cerrojos = new ConcurrentHashMap<>();

    @SuppressWarnings("java:S107")
    public RealTradingService(AccountingUseCase accountingService,
            InstanciaEstrategiaRepository instanciaRepo,
            PosicionRepositoryPort posicionRepo,
            ProcessedSignalRegistry signalRegistry,
            ExchangePort.Conexion conexion,
            TransactionTemplate tx,
            ApplicationEventPublisher eventos,
            @Value("${cryptoapp.real.max-euros:0}") BigDecimal maxEuros,
            @Value("${cryptoapp.real.max-perdida:10}") BigDecimal maxPerdida) {
        this.accountingService = accountingService;
        this.instanciaRepo = instanciaRepo;
        this.posicionRepo = posicionRepo;
        this.signalRegistry = signalRegistry;
        this.conexion = conexion;
        this.tx = tx;
        this.eventos = eventos;
        this.maxEuros = maxEuros;
        this.maxPerdida = maxPerdida;
    }

    // ---------------------------------------------------------------- señales

    @Override
    public void onSignal(Long instanciaId, SignalDTO signal) {
        enExclusiva(instanciaId, () -> {
            InstanciaEstrategia e = instanciaRepo.findById(instanciaId)
                    .orElseThrow(() -> new ValidationException("Estrategia no encontrada: " + instanciaId));
            if (signalRegistry.seen(instanciaId, signal.idempotencyKey()) || EstadoEstrategia.ACTIVA != e.getEstado()
                    || !PaperTradingService.senalCorrespondeALaInstancia(e, signal)) {
                return;
            }
            switch (signal.getAction()) {
                case "BUY" -> comprar(e, signal);
                case "SELL" -> vender(e, signal);
                default -> log.warn("[{}] {} {} ignorada: en real no hay cortos", instanciaId, signal.getAction(),
                        signal.getSymbol());
            }
            signalRegistry.mark(instanciaId, signal.idempotencyKey());
        });
    }

    /** No lanza nunca: una compra fallida no debe reintentarse más tarde, a otro precio. */
    private void comprar(InstanciaEstrategia e, SignalDTO signal) {
        try {
            String base = base(signal.getSymbol());
            ExchangePort exchange = conexion.conectar();
            ExchangePort.Reglas reglas = exchange.reglas(base);
            // La señal trae el precio del cierre de la vela: se compra al de ahora, y con él se decide el tamaño.
            BigDecimal precio = exchange.precio(base);
            if (fueraDelRango(precio, signal)) {
                log.warn("[{}] BUY {} rechazado: el precio ({}) ya ha llegado al stop ({}) o al objetivo ({})", e.getId(),
                        signal.getSymbol(), precio, signal.getStopLoss(), signal.getTakeProfit());
                return;
            }
            SignalDTO actual = conPrecio(signal, precio);
            Posicion p = tx.execute(status -> apuntarCompra(e.getId(), actual, exchange.nombre(), reglas));
            if (p == null) {
                return;
            }
            Orden compra;
            try {
                compra = exchange.comprar(base, p.getMargenInvertido(), UUID.fromString(p.getOrdenEntrada()));
            } catch (ExchangeException ex) {
                if (!ex.isIncierta()) {
                    anularCompra(p, ex.getMessage());
                    return;
                }
                throw ex;
            }
            if (confirmarCompra(p, esperar(exchange, base, compra))) {
                avanzar(p, exchange);
            }
        } catch (RuntimeException ex) {
            log.error("[{}] BUY {} sin terminar; si llegó a apuntarse, se revisará sola", e.getId(), signal.getSymbol(), ex);
        }
    }

    /** Sin stop o sin objetivo no hay nada que comparar: la falta de stop la rechaza el dimensionado. */
    private static boolean fueraDelRango(BigDecimal precio, SignalDTO signal) {
        return signal.getStopLoss() != null && precio.compareTo(signal.getStopLoss()) <= 0
                || signal.getTakeProfit() != null && precio.compareTo(signal.getTakeProfit()) >= 0;
    }

    /** Copia con lo que usa una compra: la señal original no se toca. */
    private static SignalDTO conPrecio(SignalDTO signal, BigDecimal precio) {
        SignalDTO copia = new SignalDTO();
        copia.setAction(signal.getAction());
        copia.setSymbol(signal.getSymbol());
        copia.setPrice(precio);
        copia.setStopLoss(signal.getStopLoss());
        copia.setTakeProfit(signal.getTakeProfit());
        return copia;
    }

    private Posicion apuntarCompra(Long instanciaId, SignalDTO signal, String exchange, ExchangePort.Reglas reglas) {
        InstanciaEstrategia e = instanciaRepo.findByIdWithLock(instanciaId).orElseThrow();
        if (EstadoEstrategia.ACTIVA != e.getEstado()
                || posicionRepo.existsByInstanciaAndSimboloAndAbiertaTrue(e, signal.getSymbol())) {
            return null;
        }
        BigDecimal perdido = e.getCapitalAsignado().subtract(e.getCapitalReservado()).subtract(e.getCapitalComprometido());
        if (perdido.compareTo(maxPerdida) >= 0) {
            log.error("[{}] BUY {} rechazado: la estrategia ya ha perdido {} EUR (máximo {})", instanciaId,
                    signal.getSymbol(), perdido, maxPerdida);
            return null;
        }
        RiskRules.Sizing tamano = PaperTradingService.dimensionar(e, signal, Lado.LONG);
        if (tamano == null) {
            return null;
        }
        // Al precio del stop también debe superar el mínimo: si no, no se podría vender.
        if (tamano.unidades().compareTo(reglas.minUnidades()) < 0
                || tamano.unidades().multiply(signal.getStopLoss()).compareTo(reglas.minEuros()) < 0) {
            log.warn("[{}] BUY {} rechazado: {} EUR no llega al mínimo del exchange", instanciaId, signal.getSymbol(),
                    tamano.nocional());
            return null;
        }

        Posicion p = new Posicion();
        p.setInstancia(e);
        p.setSimbolo(signal.getSymbol());
        p.setPrecioEntrada(PaperTradingService.precioDeEntrada(signal, Lado.LONG));
        p.setMargenInvertido(tamano.nocional().setScale(2, RoundingMode.DOWN));
        p.setStopLoss(signal.getStopLoss());
        p.setTakeProfit(signal.getTakeProfit());
        p.setRiesgo(tamano.riesgo());
        p.setExchange(exchange);
        p.setOrdenEntrada(UUID.randomUUID().toString());
        p = posicionRepo.save(p);
        accountingService.commitCapital(instanciaId, p.getMargenInvertido(), p.getRiesgo(), referencia(p, "open"));
        return p;
    }

    private void vender(InstanciaEstrategia e, SignalDTO signal) {
        Posicion p = posicionRepo.findByInstanciaAndSimboloAndAbiertaTrue(e, signal.getSymbol()).orElse(null);
        if (p == null) {
            return; // lo normal si el stop del exchange saltó antes
        }
        // Si la base de datos falla aquí, la señal se reintenta; después ya no hace falta.
        pedirSalida(p, MotivoCierre.de(signal.getReason()));
        log.info("[{}] SELL {} ({})", e.getId(), p.getSimbolo(), signal.getReason());
        intentar(p, null);
    }

    // ---------------------------------------------------------------- la posición, paso a paso

    /** Termina lo que se quedó a medias y comprueba los stops, también de las estrategias en pausa. */
    @Scheduled(fixedDelayString = "${cryptoapp.real.vigilar-ms:30000}",
            initialDelayString = "${cryptoapp.real.vigilar-ms:30000}")
    public void vigilar() {
        List<Posicion> abiertas = posicionRepo.findByInstanciaEsRealTrueAndAbiertaTrue();
        if (abiertas.isEmpty()) {
            return;
        }
        ExchangePort exchange;
        try {
            exchange = conexion.conectar();
        } catch (RuntimeException ex) {
            log.error("Hay {} posiciones reales abiertas y no se puede conectar con el exchange", abiertas.size(), ex);
            return;
        }
        abiertas.forEach(p -> repasar(p, exchange));
    }

    /** Avisa si el repaso ha cerrado la posición o pedido su salida, ya fuera del cerrojo. */
    private void repasar(Posicion p, ExchangePort exchange) {
        Long instanciaId = p.getInstancia().getId();
        AtomicBoolean cambiada = new AtomicBoolean();
        enExclusiva(instanciaId, () -> posicionRepo.findById(p.getId()).filter(Posicion::isAbierta).ifPresent(actual -> {
            boolean sinSalidaPedida = actual.getOrdenSalida() == null;
            intentar(actual, exchange);
            cambiada.set(!actual.isAbierta() || sinSalidaPedida && actual.getOrdenSalida() != null);
        }));
        if (cambiada.get()) {
            eventos.publishEvent(new PosicionCambiada(instanciaId, p.getSimbolo()));
        }
    }

    private void intentar(Posicion p, ExchangePort conectado) {
        try {
            avanzar(p, conectado != null ? conectado : conexion.conectar());
        } catch (RuntimeException ex) {
            log.error("Posición real {} ({}) sin terminar; se reintentará sola", p.getId(), p.getSimbolo(), ex);
        }
    }

    /** Da los pasos que falten: confirmar la compra, vender si toca o, si no, tener el stop puesto en el exchange. */
    private void avanzar(Posicion p, ExchangePort exchange) {
        if (!exchange.nombre().equals(p.getExchange())) {
            throw new ExchangeException("La posición " + p.getId() + " está en " + p.getExchange()
                    + " y las claves son de " + exchange.nombre());
        }
        String base = base(p.getSimbolo());
        if (p.getUnidades() == null) {
            Optional<Orden> compra = buscar(exchange, base, p.getOrdenEntrada());
            if (compra.isEmpty() && p.getFechaCreacion().isBefore(Instant.now().minus(COMPRA_PERDIDA))) {
                anularCompra(p, "el exchange no la conoce");
            }
            if (compra.isEmpty() || !confirmarCompra(p, compra.get())) {
                return;
            }
        }
        if (p.getOrdenSalida() == null && estaBajoElStop(p, exchange, base)) {
            log.warn("{} está por debajo de su stop ({}) y no se ha vendido: se vende a mercado", p.getSimbolo(),
                    p.getStopLoss());
            pedirSalida(p, MotivoCierre.STOP);
        }
        if (p.getOrdenStop() != null) {
            Optional<Orden> stop = revisarStop(p, exchange, base);
            if (stop.isPresent() && stop.get().estado() == Estado.ABIERTA) {
                return; // en su sitio, o cancelándose si hay que vender
            }
            if (!p.isAbierta()) {
                return;
            }
        }
        if (p.getOrdenSalida() != null) {
            venderResto(p, exchange, base);
        } else {
            ponerStop(p, exchange, base);
        }
    }

    /**
     * El stop del exchange puede no bastar: el de Bit2Me vende con un límite y no se llena si el precio salta de golpe,
     * y el exchange puede rechazarlo. Con la estrategia en pausa nadie más mira la posición.
     */
    private static boolean estaBajoElStop(Posicion p, ExchangePort exchange, String base) {
        try {
            return exchange.precio(base).compareTo(p.getStopLoss()) < 0;
        } catch (ExchangeException ex) {
            // Sin precio no se decide nada, pero hay que seguir: lo primero es que el stop esté puesto.
            log.warn("Sin precio de {}: no se puede comprobar si ha cruzado el stop", p.getSimbolo(), ex);
            return false;
        }
    }

    /** Lee el stop; si hay que vender lo cancela antes, porque retiene las unidades. */
    private Optional<Orden> revisarStop(Posicion p, ExchangePort exchange, String base) {
        Optional<Orden> stop = buscar(exchange, base, p.getOrdenStop());
        if (p.getOrdenSalida() != null && stop.isPresent() && stop.get().estado() == Estado.ABIERTA) {
            try {
                exchange.cancelar(base, stop.get().id());
            } catch (ExchangeException ex) {
                log.warn("No se pudo cancelar el stop de {}: quizá acaba de saltar", p.getSimbolo(), ex);
            }
            stop = Optional.of(esperar(exchange, base, stop.get()));
        }
        // Si no aparece se conserva su id: puede tardar en verse, y olvidarla dejaría las unidades retenidas sin saberlo.
        if (stop.isPresent() && stop.get().estado() != Estado.ABIERTA) {
            Orden orden = stop.get();
            tx.executeWithoutResult(status -> {
                p.setOrdenStop(null);
                if (orden.unidades().signum() > 0) {
                    p.setMotivoCierre(MotivoCierre.STOP); // aunque ya se hubiera pedido salir por otra cosa
                    if (p.getOrdenSalida() == null) {
                        p.setOrdenSalida(UUID.randomUUID().toString()); // saltó a medias: hay que vender el resto
                    }
                }
                anotarVenta(p, orden);
            });
        }
        return stop;
    }

    private void ponerStop(Posicion p, ExchangePort exchange, String base) {
        if (p.getOrdenStop() == null) {
            p.setOrdenStop(UUID.randomUUID().toString());
            guardar(p);
        }
        try {
            exchange.ponerStop(base, p.getUnidades(), p.getStopLoss(), UUID.fromString(p.getOrdenStop()));
            log.info("Stop de {} puesto en {} a {}", p.getSimbolo(), p.getExchange(), p.getStopLoss());
        } catch (ExchangeException ex) {
            // Mientras tanto lo vigila el motor de la estrategia, que manda un SELL si el precio lo toca.
            log.error("Posición {} ({}) SIN stop en el exchange; se reintentará solo", p.getId(), p.getSimbolo(), ex);
        }
    }

    private void venderResto(Posicion p, ExchangePort exchange, String base) {
        BigDecimal resto = p.getUnidades().subtract(p.getUnidadesVendidas());
        // Puede haberse enviado en un intento anterior del que no se supo el resultado.
        Orden venta = buscar(exchange, base, p.getOrdenSalida()).orElse(null);
        if (venta == null) {
            try {
                venta = exchange.vender(base, resto, UUID.fromString(p.getOrdenSalida()));
            } catch (ExchangeException ex) {
                if (ex.isIncierta() || llegaAlMinimo(resto, exchange, base) || hayRetenidas(p, resto, exchange, base)) {
                    throw ex; // se reintentará
                }
                log.error("Quedan {} {} en {} que no llegan al mínimo para venderse: la posición se cierra sin ellos",
                        resto, base, p.getExchange(), ex);
                tx.executeWithoutResult(status -> cerrar(p, null));
                return;
            }
        }
        Orden resultado = esperar(exchange, base, venta);
        if (resultado.estado() != Estado.ABIERTA) {
            tx.executeWithoutResult(status -> {
                p.setOrdenSalida(UUID.randomUUID().toString()); // si se canceló, el resto va en otra orden
                anotarVenta(p, resultado);
            });
        }
    }

    /** Un stop cuya respuesta se perdió puede estar vivo sin verse: entonces es él quien retiene las monedas. */
    private static boolean hayRetenidas(Posicion p, BigDecimal unidades, ExchangePort exchange, String base) {
        if (p.getOrdenStop() == null) {
            return false;
        }
        BigDecimal libres = exchange.saldos().getOrDefault(base, BigDecimal.ZERO);
        return libres.compareTo(unidades) < 0;
    }

    private static boolean llegaAlMinimo(BigDecimal unidades, ExchangePort exchange, String base) {
        ExchangePort.Reglas reglas = exchange.reglas(base);
        BigDecimal vendibles = unidades.setScale(reglas.decimales(), RoundingMode.DOWN);
        if (vendibles.compareTo(reglas.minUnidades()) < 0) {
            return false;
        }
        BigDecimal valor = vendibles.multiply(exchange.precio(base));
        return valor.compareTo(reglas.minEuros()) >= 0;
    }

    // ---------------------------------------------------------------- cuentas

    /** @return true si la posición queda abierta de verdad */
    private boolean confirmarCompra(Posicion p, Orden compra) {
        if (compra.estado() == Estado.ABIERTA) {
            return false;
        }
        if (compra.unidades().signum() <= 0) {
            anularCompra(p, "el exchange la canceló");
            return false;
        }
        boolean enMoneda = base(p.getSimbolo()).equalsIgnoreCase(compra.monedaComision());
        BigDecimal unidades = unidadesRecibidas(base(p.getSimbolo()), compra);
        BigDecimal comision = enMoneda ? BigDecimal.ZERO : comisionEnEuros(base(p.getSimbolo()), compra);
        p.setUnidades(unidades);
        p.setUnidadesVendidas(BigDecimal.ZERO);
        p.setPrecioEntrada(compra.euros().divide(unidades, SCALE, RoundingMode.HALF_UP));
        p.setComisiones(comision);
        p.setFlujoEuros(compra.euros().add(comision).negate());
        guardar(p);
        log.info("[{}] Compra real {} {} u. @ {} (comisión {} {})", p.getInstancia().getId(), p.getSimbolo(), unidades,
                p.getPrecioEntrada(), compra.comision(), compra.monedaComision());
        return true;
    }

    /** Si cobra la comisión en la moneda comprada, se reciben menos unidades y no hay más euros que pagar. */
    static BigDecimal unidadesRecibidas(String base, Orden compra) {
        boolean enMoneda = base.equalsIgnoreCase(compra.monedaComision());
        return (enMoneda ? compra.unidades().subtract(compra.comision()) : compra.unidades())
                .setScale(SCALE, RoundingMode.DOWN);
    }

    private void anularCompra(Posicion p, String motivo) {
        tx.executeWithoutResult(status -> {
            p.setMotivoCierre(MotivoCierre.CANCELLED);
            contabilizar(p, BigDecimal.ZERO, "anulada");
            posicionRepo.save(p);
        });
        log.warn("[{}] Compra de {} anulada: {}", p.getInstancia().getId(), p.getSimbolo(), motivo);
    }

    /** Dentro de una transacción: suma lo vendido por la orden y, si se vendió todo, cierra. */
    private void anotarVenta(Posicion p, Orden venta) {
        BigDecimal comision = comisionEnEuros(base(p.getSimbolo()), venta);
        p.setUnidadesVendidas(p.getUnidadesVendidas().add(venta.unidades()));
        p.setComisiones(p.getComisiones().add(comision));
        p.setFlujoEuros(p.getFlujoEuros().add(venta.euros()).subtract(comision));
        if (venta.estado() == Estado.EJECUTADA) {
            cerrar(p, venta.hora());
        } else {
            posicionRepo.save(p);
        }
    }

    static BigDecimal comisionEnEuros(String base, Orden orden) {
        if (EURO.equalsIgnoreCase(orden.monedaComision())) {
            return orden.comision();
        }
        if (base.equalsIgnoreCase(orden.monedaComision()) && orden.unidades().signum() > 0) {
            return orden.comision().multiply(orden.euros()).divide(orden.unidades(), SCALE, RoundingMode.HALF_UP);
        }
        if (orden.comision().signum() != 0) {
            log.error("Comisión de {} {} en la orden {}: no sale de las cuentas en euros", orden.comision(),
                    orden.monedaComision(), orden.id());
        }
        return BigDecimal.ZERO;
    }

    /**
     * Lo que no se haya podido vender cuenta como perdido: esas monedas siguen en el exchange, fuera de la app.
     *
     * @param hora la de la orden que cierra la posición; nula, ahora
     */
    private void cerrar(Posicion p, Instant hora) {
        if (p.getUnidadesVendidas().signum() > 0) {
            BigDecimal pagado = p.getUnidades().multiply(p.getPrecioEntrada());
            BigDecimal cobrado = p.getFlujoEuros().add(pagado).add(p.getComisiones());
            p.setPrecioSalida(cobrado.divide(p.getUnidadesVendidas(), SCALE, RoundingMode.HALF_UP));
        }
        contabilizar(p, p.getFlujoEuros(), "close");
        if (hora != null) {
            p.setFechaCierre(hora);
        }
        posicionRepo.save(p);
        log.info("[{}] Cierre real {} @ {} (PnL neto {}, comisiones {})", p.getInstancia().getId(), p.getSimbolo(),
                p.getPrecioSalida(), p.getPnl(), p.getComisiones());
    }

    private void contabilizar(Posicion p, BigDecimal pnl, String motivo) {
        accountingService.closeTrade(p.getInstancia().getWalletAsociada(), p.getInstancia().getId(),
                p.getMargenInvertido(), pnl, p.getRiesgo(), referencia(p, motivo));
        p.setAbierta(false);
        p.setPnl(pnl);
        p.setFechaCierre(Instant.now());
    }

    // ---------------------------------------------------------------- arranque y final

    @Override
    public void validarAlta(BigDecimal capital, List<String> simbolos) {
        simbolos.forEach(RealTradingService::base);
        exigirTope(capital);
    }

    /** @param capital lo que se quiere añadir a lo ya repartido en estrategias reales */
    private void exigirTope(BigDecimal capital) {
        if (maxEuros.signum() <= 0) {
            throw new ValidationException("El modo real está apagado");
        }
        BigDecimal total = reales().stream().map(InstanciaEstrategia::getCapitalAsignado).reduce(capital, BigDecimal::add);
        if (total.compareTo(maxEuros) > 0) {
            throw new ValidationException("Con " + total + " EUR se superaría el máximo de " + maxEuros + " EUR reales");
        }
    }

    private List<InstanciaEstrategia> reales() {
        return instanciaRepo.findByEsRealTrueAndEstadoNot(EstadoEstrategia.TERMINADA);
    }

    @Override
    public boolean hayEstrategiasReales() {
        return !reales().isEmpty();
    }

    @Override
    public void prepararArranque(Long instanciaId) {
        InstanciaEstrategia e = instanciaRepo.findById(instanciaId).filter(InstanciaEstrategia::isEsReal).orElse(null);
        if (e == null) {
            return;
        }
        exigirTope(BigDecimal.ZERO);
        enExclusiva(instanciaId, () -> {
            ExchangePort exchange = conexion.conectar();
            posicionRepo.findByInstanciaAndAbiertaTrue(e).forEach(p -> avanzar(p, exchange));

            Map<String, BigDecimal> saldos = exchange.saldos();
            for (Posicion p : posicionRepo.findByInstanciaAndAbiertaTrue(e)) {
                // Con el stop puesto, el exchange ya tiene retenidas las unidades: están.
                BigDecimal libres = saldos.getOrDefault(base(p.getSimbolo()), BigDecimal.ZERO);
                if (p.getUnidades() == null || p.getOrdenSalida() != null
                        || libres.compareTo(p.getUnidades()) < 0
                                && buscar(exchange, base(p.getSimbolo()), p.getOrdenStop()).isEmpty()) {
                    throw new ValidationException("La posición de " + p.getSimbolo()
                            + " no cuadra con el exchange o está a medias: revísala antes de arrancar");
                }
            }
            BigDecimal esperado = reales().stream().map(InstanciaEstrategia::getCapitalReservado)
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
            for (Posicion p : posicionRepo.findByInstanciaEsRealTrueAndAbiertaTrue()) {
                if (p.getFlujoEuros() != null) { // la comisión de la compra ya se pagó, pero se descuenta al cerrar
                    esperado = esperado.add(p.getMargenInvertido()).add(p.getFlujoEuros());
                }
            }
            BigDecimal euros = saldos.getOrDefault(EURO, BigDecimal.ZERO);
            if (euros.add(MARGEN_EUROS).compareTo(esperado) < 0) {
                throw new ValidationException("En " + exchange.nombre() + " hay " + euros
                        + " EUR libres y las estrategias cuentan con " + esperado);
            }
        });
    }

    @Override
    public void liquidar(Long instanciaId) {
        enExclusiva(instanciaId, () -> {
            InstanciaEstrategia e = instanciaRepo.findById(instanciaId)
                    .orElseThrow(() -> new ValidationException("Estrategia no encontrada: " + instanciaId));
            List<Posicion> abiertas = posicionRepo.findByInstanciaAndAbiertaTrue(e);
            // Todas, aunque falle la primera: el repaso las terminará.
            abiertas.forEach(p -> pedirSalida(p, MotivoCierre.TERMINATED));
            if (!abiertas.isEmpty()) {
                ExchangePort exchange = conexion.conectar();
                abiertas.forEach(p -> avanzar(p, exchange));
            }
            tx.executeWithoutResult(status -> {
                InstanciaEstrategia actual = instanciaRepo.findByIdWithLock(instanciaId).orElseThrow();
                if (EstadoEstrategia.TERMINADA == actual.getEstado()) {
                    return;
                }
                if (!posicionRepo.findByInstanciaAndAbiertaTrue(actual).isEmpty()) {
                    throw new ExchangeException("Aún se están vendiendo posiciones: vuelve a intentarlo en un minuto");
                }
                accountingService.closeStrategy(actual.getWalletAsociada(), instanciaId);
            });
        });
    }

    // ---------------------------------------------------------------- auxiliares

    /** El motivo se apunta al pedir la salida: vender puede llevar varios pasos y un reinicio por medio. */
    private void pedirSalida(Posicion p, MotivoCierre motivo) {
        if (p.getOrdenSalida() == null) {
            p.setOrdenSalida(UUID.randomUUID().toString());
            p.setMotivoCierre(motivo);
            guardar(p);
        }
    }

    private void guardar(Posicion p) {
        tx.executeWithoutResult(status -> posicionRepo.save(p));
    }

    private static Optional<Orden> buscar(ExchangePort exchange, String base, String id) {
        return exchange.buscar(base, UUID.fromString(id));
    }

    /** Una orden a mercado tarda un instante en llenarse. Si sigue abierta, la recogerá el repaso. */
    private static Orden esperar(ExchangePort exchange, String base, Orden orden) {
        Orden actual = orden;
        for (int i = 0; i < CONSULTAS && actual.estado() == Estado.ABIERTA; i++) {
            try {
                Thread.sleep(ESPERA_MS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return actual;
            }
            actual = exchange.buscar(base, orden.id()).orElse(actual);
        }
        return actual;
    }

    private static String base(String simbolo) {
        if (!simbolo.endsWith(EURO) || simbolo.length() == EURO.length()) {
            throw new ValidationException("En real solo se opera contra el euro (BTCEUR), no con " + simbolo);
        }
        return simbolo.substring(0, simbolo.length() - EURO.length());
    }

    private static String referencia(Posicion p, String motivo) {
        return "posicion:" + p.getId() + ":" + motivo;
    }

    private void enExclusiva(Long instanciaId, Runnable accion) {
        ReentrantLock cerrojo = cerrojos.computeIfAbsent(instanciaId, id -> new ReentrantLock());
        cerrojo.lock();
        try {
            accion.run();
        } finally {
            cerrojo.unlock();
        }
    }
}
