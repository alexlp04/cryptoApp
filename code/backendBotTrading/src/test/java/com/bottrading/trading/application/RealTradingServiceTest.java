package com.bottrading.trading.application;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.jdbc.JdbcTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.bottrading.shared.exceptions.ExchangeException;
import com.bottrading.shared.exceptions.ValidationException;
import com.bottrading.strategy.domain.EstadoEstrategia;
import com.bottrading.strategy.domain.InstanciaEstrategia;
import com.bottrading.strategy.domain.InstanciaEstrategiaRepository;
import com.bottrading.trading.application.port.out.ExchangePort;
import com.bottrading.trading.domain.MotivoCierre;
import com.bottrading.trading.domain.Posicion;
import com.bottrading.trading.domain.PosicionRepository;
import com.bottrading.trading.infrastructure.bridge.ProcessedSignalRegistry;
import com.bottrading.trading.infrastructure.bridge.SignalDTO;
import com.bottrading.trading.infrastructure.persistence.LedgerPersistenceAdapter;
import com.bottrading.trading.infrastructure.persistence.PosicionPersistenceAdapter;
import com.bottrading.wallet.domain.Wallet;
import com.bottrading.wallet.domain.WalletType;
import com.bottrading.wallet.infrastructure.persistence.WalletPersistenceAdapter;
import com.bottrading.wallet.infrastructure.persistence.WalletRepository;

/**
 * La ejecución real contra un exchange de mentira que guarda saldos y órdenes, con la base de datos y la contabilidad de
 * verdad. Tras cada caso, lo que dice la app debe coincidir con lo que hay en el exchange.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("schema")
@Import({AccountingService.class, PosicionPersistenceAdapter.class, WalletPersistenceAdapter.class,
        LedgerPersistenceAdapter.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED) // cada paso se confirma de verdad, como en producción
@DisplayName("Ejecución real contra un exchange de mentira")
class RealTradingServiceTest {

    private static final String PAR = "BTCEUR";

    @Autowired
    private AccountingService cuentas;
    @Autowired
    private InstanciaEstrategiaRepository instancias;
    @Autowired
    private PosicionPersistenceAdapter posiciones;
    @Autowired
    private PosicionRepository repo;
    @Autowired
    private WalletRepository wallets;
    @Autowired
    private PlatformTransactionManager transacciones;
    @Autowired
    private JdbcTemplate jdbc;

    private final Falso exchange = new Falso();
    private final List<Object> avisos = new ArrayList<>();
    private RealTradingService service;
    private Long walletId;
    private Long id;
    private long reloj;

    @BeforeEach
    void crear() {
        service = servicio("50", "10");
        jdbc.update("INSERT INTO usuario (id, nombre, password_hash, eliminado) VALUES (99, 'u', 'x', 0)");
        Wallet w = new Wallet();
        w.setNombre("real");
        w.setUsuarioId(99L);
        w.setBalanceReal(new BigDecimal("50"));
        w.setBalanceDisponible(new BigDecimal("50"));
        w.setType(WalletType.REAL);
        walletId = wallets.save(w).getId();
        InstanciaEstrategia i = InstanciaEstrategia.inicializar("S", null, "12h", List.of(PAR), true, walletId,
                new BigDecimal("0.02"), new BigDecimal("50"));
        id = instancias.save(i).getId();
        cuentas.activateStrategy(walletId, id, new BigDecimal("50"));
    }

    @AfterEach
    void limpiar() {
        JdbcTestUtils.deleteFromTables(jdbc, "posicion", "ledger_entry", "instancia_simbolos", "instancia_estrategia", "wallet",
                "usuario");
    }

    /** Un servicio nuevo es también una aplicación recién arrancada: solo sabe lo que está en la base de datos. */
    private RealTradingService servicio(String maxEuros, String maxPerdida) {
        return new RealTradingService(cuentas, instancias, posiciones, new ProcessedSignalRegistry(), () -> exchange,
                new TransactionTemplate(transacciones), avisos::add, new BigDecimal(maxEuros), new BigDecimal(maxPerdida));
    }

    private void senal(String accion, String precio) {
        senal(accion, precio, "SIGNAL");
    }

    private void senal(String accion, String precio, String motivo) {
        SignalDTO s = new SignalDTO();
        s.setAction(accion);
        s.setSymbol(PAR);
        s.setTimeframe("12h");
        s.setPrice(new BigDecimal(precio));
        s.setTimestamp(++reloj);
        s.setReason(motivo);
        if ("BUY".equals(accion)) {
            s.setStopLoss(new BigDecimal("45000"));
            s.setTakeProfit(new BigDecimal("70000"));
        }
        service.onSignal(id, s);
    }

    private InstanciaEstrategia estrategia() {
        return instancias.findById(id).orElseThrow();
    }

    private Posicion unica() {
        List<Posicion> todas = repo.findAll();
        assertEquals(1, todas.size());
        return todas.get(0);
    }

    private static void igual(String esperado, BigDecimal real) {
        assertEquals(0, new BigDecimal(esperado).compareTo(real), () -> esperado + " != " + real);
    }

    /** Sin nada abierto: el dinero de la estrategia es el del exchange y no queda ninguna orden viva. */
    private void cuadraCerrado() {
        InstanciaEstrategia e = estrategia();
        igual("0", e.getCapitalComprometido());
        igual("0", e.getRiesgoAbierto());
        igual("0", exchange.saldos().get("BTC"));
        igual(exchange.saldos().get("EUR").toPlainString(), e.getCapitalReservado());
        assertEquals(0, exchange.vivas());
        igual("0", cuentas.desvioDelInvariante(walletId));
    }

    /** Como {@link #cuadraCerrado}, pero en el exchange quedan monedas que no se pueden vender. */
    private void cuadraCerradoSalvoRestos() {
        assertTrue(exchange.saldos().get("BTC").signum() > 0);
        exchange.retirar("BTC", exchange.saldos().get("BTC").toPlainString());
        cuadraCerrado();
    }

    private void pausar() {
        InstanciaEstrategia e = estrategia();
        e.setEstado(EstadoEstrategia.DETENIDA);
        instancias.save(e);
    }

    @Test
    @DisplayName("Compra, deja el stop puesto, vende y el resultado es el del exchange, comisiones incluidas")
    void round_trip() {
        senal("BUY", "50000");

        Posicion p = unica();
        igual("9.95", exchange.gastado); // arriesga 1 €: el 2 % de 50, con el stop un 10 % por debajo
        igual("50000", p.getPrecioEntrada());
        igual("0.000199", p.getUnidades());
        assertEquals(1, exchange.vivas(), "el stop está en el exchange");

        exchange.precio = new BigDecimal("60000");
        senal("SELL", "60000");

        p = unica();
        assertFalse(p.isAbierta());
        igual("60000", p.getPrecioSalida());
        igual("1.935275", p.getPnl()); // 11,94 - 9,95 - 0,024875 - 0,02985
        igual("0.054725", p.getComisiones());
        cuadraCerrado();
    }

    @Test
    @DisplayName("Si salta el stop del exchange, el repaso lo anota aunque la aplicación se haya reiniciado")
    void exchange_stop() {
        senal("BUY", "50000");
        exchange.saltaElStop("1");
        service = servicio("50", "10");

        service.vigilar();

        assertFalse(unica().isAbierta());
        igual("45000", unica().getPrecioSalida());
        cuadraCerrado();
        assertDoesNotThrow(() -> senal("SELL", "45000"), "el SELL del motor llega tarde y no hace nada");
        assertEquals(0, exchange.ventas);
    }

    @Test
    @DisplayName("Un stop que salta a medias vende el resto a mercado")
    void partial_stop() {
        senal("BUY", "50000");
        exchange.saltaElStop("0.3");

        service.vigilar();

        assertFalse(unica().isAbierta());
        assertEquals(1, exchange.ventas);
        cuadraCerrado();
    }

    @Test
    @DisplayName("Una compra cuya respuesta se pierde se encuentra por su id y no se repite")
    void lost_buy_response() {
        exchange.pierdeRespuesta = true;
        senal("BUY", "50000");
        assertNull(unica().getUnidades(), "aún no se sabe");
        senal("BUY", "50000");

        service.vigilar();

        igual("0.000199", unica().getUnidades());
        assertEquals(1, exchange.compras);
        assertEquals(1, exchange.vivas());
    }

    @Test
    @DisplayName("Una compra que nunca llegó se anula pasado un minuto, no antes, y devuelve el capital")
    void buy_never_arrived() {
        exchange.noLlega = true;
        senal("BUY", "50000");
        service.vigilar();
        assertTrue(unica().isAbierta());

        Posicion p = unica();
        p.setFechaCreacion(Instant.now().minusSeconds(90));
        repo.save(p);
        service.vigilar();

        assertFalse(unica().isAbierta());
        igual("50", estrategia().getCapitalReservado());
        cuadraCerrado();
    }

    @Test
    @DisplayName("Una compra rechazada por el exchange se anula al momento y no se reintenta")
    void rejected_buy() {
        exchange.rechaza = true;
        senal("BUY", "50000");

        assertFalse(unica().isAbierta());
        cuadraCerrado();
    }

    @Test
    @DisplayName("Una venta cuya respuesta se pierde no se envía dos veces")
    void lost_sell_response() {
        senal("BUY", "50000");
        exchange.pierdeRespuesta = true;
        senal("SELL", "50000");
        assertTrue(unica().isAbierta());

        service.vigilar();

        assertEquals(1, exchange.ventas);
        cuadraCerrado();
    }

    @Test
    @DisplayName("Si el stop no se puede poner, el repaso lo pone después")
    void stop_is_retried() {
        exchange.rechazaStop = true;
        senal("BUY", "50000");
        assertEquals(0, exchange.vivas());

        exchange.rechazaStop = false;
        service.vigilar();

        assertEquals(1, exchange.vivas());
        service.vigilar();
        assertEquals(1, exchange.vivas(), "no pone dos");
    }

    @Test
    @DisplayName("Un stop que el exchange cancela (en Bit2Me caducan) se vuelve a poner en el siguiente repaso")
    void expired_stop() {
        senal("BUY", "50000");
        String caducado = unica().getOrdenStop();
        exchange.cancelarTodo();

        service.vigilar();

        String nuevo = unica().getOrdenStop();
        assertNotEquals(caducado, nuevo);
        assertEquals(1, exchange.vivas());
        igual("0.000199", exchange.retenidas());
        assertTrue(unica().isAbierta());

        service.vigilar();
        assertEquals(nuevo, unica().getOrdenStop(), "no pone otro");
        assertEquals(1, exchange.vivas());
    }

    @Test
    @DisplayName("Un stop de respuesta perdida que tarda en aparecer no se pierde de vista: luego se puede vender")
    void late_stop() {
        exchange.stopInvisible = true;
        senal("BUY", "50000");
        service.vigilar();

        exchange.stopInvisible = false;
        senal("SELL", "50000");

        assertFalse(unica().isAbierta());
        cuadraCerrado();
    }

    @Test
    @DisplayName("Con el precio bajo el stop y el stop sin ejecutar, el repaso vende aunque la estrategia esté en pausa")
    void stop_that_does_not_fill() {
        senal("BUY", "50000");
        pausar();
        exchange.precio = new BigDecimal("40000"); // el stop de 45000 sigue abierto: su límite se quedó arriba

        service.vigilar();

        assertFalse(unica().isAbierta());
        assertEquals(1, exchange.ventas);
        cuadraCerrado();
    }

    @Test
    @DisplayName("Si el exchange nunca acepta el stop, el repaso vende cuando el precio lo cruza")
    void stop_never_accepted() {
        exchange.rechazaStop = true;
        senal("BUY", "50000");
        pausar();
        service.vigilar();
        assertTrue(unica().isAbierta(), "por encima del stop no vende");

        exchange.precio = new BigDecimal("44000");
        service.vigilar();

        assertFalse(unica().isAbierta());
        cuadraCerrado();
    }

    @Test
    @DisplayName("Sin precio del exchange no se vende ni se deja de poner el stop")
    void no_price() {
        exchange.rechazaStop = true;
        senal("BUY", "50000");
        exchange.sinPrecio = true;
        exchange.rechazaStop = false;
        service.vigilar();

        assertTrue(unica().isAbierta());
        assertEquals(1, exchange.vivas());
    }

    @Test
    @DisplayName("Un resto que no llega al mínimo en euros no bloquea la posición: se cierra con lo vendido")
    void unsellable_rest() {
        senal("BUY", "50000");
        exchange.saltaElStop("0.7"); // quedan unos 3 €, y el mínimo son 5

        service.vigilar();

        Posicion p = unica();
        assertFalse(p.isAbierta());
        igual("45000", p.getPrecioSalida());
        assertEquals(0, exchange.ventas);
        cuadraCerradoSalvoRestos();
    }

    @Test
    @DisplayName("Una posición entera que ya no llega al mínimo se da por perdida sin precio de salida")
    void unsellable_position() {
        senal("BUY", "50000");
        exchange.precio = new BigDecimal("20000"); // los 9,95 € valen ahora menos de 4

        service.vigilar();

        Posicion p = unica();
        assertFalse(p.isAbierta());
        assertNull(p.getPrecioSalida());
        igual("-9.974875", p.getPnl());
        cuadraCerradoSalvoRestos();
    }

    @Test
    @DisplayName("No da por perdidas unas monedas que retiene un stop que aún no se ve")
    void held_by_invisible_stop() {
        exchange.stopInvisible = true;
        senal("BUY", "50000");
        exchange.precio = new BigDecimal("20000"); // vale menos que el mínimo

        service.vigilar();

        assertTrue(unica().isAbierta());
        assertEquals(1, exchange.vivas(), "el stop sigue vivo y puede vender");
    }

    @Test
    @DisplayName("Un rechazo por otro motivo no abandona la posición: se reintenta")
    void rejected_sell_is_retried() {
        senal("BUY", "50000");
        exchange.rechaza = true;
        senal("SELL", "50000");
        assertTrue(unica().isAbierta());

        exchange.rechaza = false;
        service.vigilar();

        assertFalse(unica().isAbierta());
        cuadraCerrado();
    }

    @Test
    @DisplayName("Terminar vende todo y cierra la estrategia; si no se puede vender, sigue como estaba")
    void liquidate() {
        senal("BUY", "50000");
        exchange.rechaza = true;
        assertThrows(ExchangeException.class, () -> service.liquidar(id));
        assertEquals(EstadoEstrategia.ACTIVA, estrategia().getEstado());

        exchange.rechaza = false;
        service.liquidar(id);

        assertEquals(EstadoEstrategia.TERMINADA, estrategia().getEstado());
        assertFalse(unica().isAbierta());
        igual(exchange.saldos().get("EUR").toPlainString(), wallets.findById(walletId).orElseThrow().getBalanceDisponible());
    }

    @Test
    @DisplayName("No compra por debajo del mínimo del exchange ni tras perder el máximo")
    void refuses_to_buy() {
        exchange.minimo = new BigDecimal("9.5"); // al precio del stop valdría 9 €
        senal("BUY", "50000");
        assertEquals(0, repo.count());

        exchange.minimo = new BigDecimal("5");
        service = servicio("50", "0.05");
        senal("BUY", "50000");
        exchange.saltaElStop("1");
        service.vigilar();
        senal("BUY", "50000");
        assertEquals(1, exchange.compras);
    }

    @Test
    @DisplayName("Apagado por defecto; encendido, solo euros y sin pasar del tope entre todas las estrategias")
    void limits() {
        BigDecimal uno = BigDecimal.ONE;
        List<String> pares = List.of(PAR);
        RealTradingService apagado = servicio("0", "10");
        assertThrows(ValidationException.class, () -> apagado.validarAlta(uno, pares));
        assertThrows(ValidationException.class, () -> apagado.prepararArranque(id));
        assertThrows(ValidationException.class, () -> service.validarAlta(uno, pares)); // ya hay 50 en marcha
        RealTradingService holgado = servicio("60", "10");
        assertDoesNotThrow(() -> holgado.validarAlta(BigDecimal.TEN, pares));
        List<String> dolares = List.of("BTCUSDT");
        assertThrows(ValidationException.class, () -> holgado.validarAlta(uno, dolares));
    }

    @Test
    @DisplayName("No arranca si faltan euros o monedas, o si las claves son de otro exchange")
    void startup_check() {
        assertDoesNotThrow(() -> service.prepararArranque(id));
        senal("BUY", "50000");
        assertDoesNotThrow(() -> service.prepararArranque(id));

        exchange.nombre = "otro";
        assertThrows(ExchangeException.class, () -> service.prepararArranque(id));
        exchange.nombre = "falso";

        exchange.retirar("EUR", "20");
        assertThrows(ValidationException.class, () -> service.prepararArranque(id));
        exchange.retirar("EUR", "-20");

        exchange.cancelarTodo();
        exchange.retirar("BTC", "0.000199"); // el usuario vendió a mano
        assertThrows(RuntimeException.class, () -> service.prepararArranque(id));
    }

    @Test
    @DisplayName("Arranca aunque falte un céntimo por redondeos, pero no dos")
    void startup_cent_margin() {
        exchange.retirar("EUR", "0.01"); // 49,99 de 50
        assertDoesNotThrow(() -> service.prepararArranque(id));

        exchange.retirar("EUR", "0.01");
        assertThrows(ValidationException.class, () -> service.prepararArranque(id));
    }

    @Test
    @DisplayName("Una comisión en una moneda ajena al par no se cuenta como euros ni resta unidades")
    void foreign_fee() {
        exchange.monedaComision = "B2M";
        senal("BUY", "50000");
        igual("0.000199", unica().getUnidades());
        igual("0", unica().getComisiones());

        exchange.precio = new BigDecimal("60000");
        senal("SELL", "60000");

        igual("0", unica().getComisiones());
        igual("1.99", unica().getPnl()); // 11,94 - 9,95
        cuadraCerrado();
    }

    @Test
    @DisplayName("Con la comisión en la moneda comprada, el stop y la venta piden lo recibido y el PnL es el de los euros")
    void base_currency_fee() {
        exchange.monedaComision = "BTC";
        senal("BUY", "50000");
        igual("0.00019851", unica().getUnidades()); // 0,000199 comprados menos 0,00000049 de comisión
        igual("0.00019851", exchange.retenidas());

        exchange.precio = new BigDecimal("60000");
        senal("SELL", "60000");

        igual("0.00019851", exchange.vendidas);
        igual(exchange.saldos().get("EUR").subtract(new BigDecimal("50")).toPlainString(), unica().getPnl());
        cuadraCerrado();
    }

    @Test
    @DisplayName("No compra si el precio ya ha llegado al stop o al objetivo de la señal, ni si no hay precio")
    void no_buy_outside_the_range() {
        for (String precio : List.of("45000", "44999", "70000", "71000")) {
            exchange.precio = new BigDecimal(precio);
            senal("BUY", "50000");
        }
        exchange.precio = new BigDecimal("50000");
        exchange.sinPrecio = true;
        senal("BUY", "50000");

        assertEquals(0, repo.count());
        assertEquals(0, exchange.compras);
    }

    @Test
    @DisplayName("Si el precio ha subido desde la señal, compra menos para arriesgar lo mismo")
    void sizes_with_the_current_price() {
        exchange.precio = new BigDecimal("52000");
        exchange.minimo = BigDecimal.ONE;
        senal("BUY", "50000");

        igual("7.40", exchange.gastado); // con el precio de la señal serían 9,95
        BigDecimal perdidaEnElStop = unica().getUnidades().multiply(exchange.precio.subtract(new BigDecimal("45000")));
        assertTrue(perdidaEnElStop.compareTo(BigDecimal.ONE) <= 0, () -> "perdería " + perdidaEnElStop);
    }

    @Test
    @DisplayName("Un stop que saltó hace días se cierra con su motivo y con la hora del exchange")
    void stop_keeps_the_exchange_time() {
        senal("BUY", "50000");
        exchange.hora = Instant.now().minus(3, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MILLIS);
        exchange.saltaElStop("1");

        service.vigilar();

        assertEquals(MotivoCierre.STOP, unica().getMotivoCierre());
        assertEquals(exchange.hora, unica().getFechaCierre());
    }

    @Test
    @DisplayName("Si el exchange no da la hora del cierre, se apunta la actual")
    void close_without_exchange_time() {
        senal("BUY", "50000");
        exchange.saltaElStop("1");

        service.vigilar();

        assertTrue(unica().getFechaCierre().isAfter(Instant.now().minusSeconds(60)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"SIGNAL", "TARGET", "STOP"})
    @DisplayName("La venta que pide el motor se cierra con su motivo")
    void sell_keeps_its_reason(String motivo) {
        senal("BUY", "50000");
        senal("SELL", "50000", motivo);

        assertEquals(MotivoCierre.valueOf(motivo), unica().getMotivoCierre());
    }

    @Test
    @DisplayName("Si el stop ya había vendido, el motivo es el stop aunque se pida salir por señal")
    void stop_wins_over_a_late_sell() {
        senal("BUY", "50000");
        exchange.saltaElStop("1");

        senal("SELL", "45000");

        assertEquals(MotivoCierre.STOP, unica().getMotivoCierre());
    }

    @Test
    @DisplayName("La venta por precio bajo el stop, con el stop rechazado, es un stop")
    void sale_below_the_stop_is_a_stop() {
        exchange.rechazaStop = true;
        senal("BUY", "50000");
        exchange.precio = new BigDecimal("44000");

        service.vigilar();

        assertEquals(MotivoCierre.STOP, unica().getMotivoCierre());
    }

    @Test
    @DisplayName("Lo vendido al terminar la estrategia queda como terminada")
    void liquidation_reason() {
        senal("BUY", "50000");

        service.liquidar(id);

        assertEquals(MotivoCierre.TERMINATED, unica().getMotivoCierre());
    }

    @Test
    @DisplayName("Una compra anulada queda como anulada")
    void cancelled_buy_reason() {
        exchange.rechaza = true;

        senal("BUY", "50000");

        assertEquals(MotivoCierre.CANCELLED, unica().getMotivoCierre());
    }

    @Test
    @DisplayName("El motivo se apunta al pedir la salida: sobrevive a un reinicio y a una segunda petición")
    void reason_survives_restart() {
        senal("BUY", "50000");
        exchange.rechaza = true;
        senal("SELL", "50000");
        assertEquals(MotivoCierre.SIGNAL, unica().getMotivoCierre(), "antes de que la venta salga");
        service = servicio("50", "10");
        assertThrows(ExchangeException.class, () -> service.liquidar(id));

        exchange.rechaza = false;
        service.vigilar();

        assertFalse(unica().isAbierta());
        assertEquals(MotivoCierre.SIGNAL, unica().getMotivoCierre());
    }

    /** Los avisos al motor que ha dado el repaso desde la última vez que se miró. */
    private void avisados(int veces) {
        assertEquals(Collections.nCopies(veces, new PosicionCambiada(id, PAR)), avisos);
        avisos.clear();
    }

    @Test
    @DisplayName("Cuando el repaso cierra por el stop avisa una vez; un repaso sin cambios, no (#187)")
    void announces_a_stop_once() {
        senal("BUY", "50000");
        service.vigilar();
        avisados(0);

        exchange.saltaElStop("1");
        service.vigilar();
        avisados(1);
        service.vigilar();
        avisados(0);
    }

    @Test
    @DisplayName("Al anular una compra perdida avisa, y antes de anularla no (#187)")
    void announces_a_cancelled_buy() {
        exchange.noLlega = true;
        senal("BUY", "50000");
        service.vigilar();
        avisados(0);

        Posicion p = unica();
        p.setFechaCreacion(Instant.now().minusSeconds(90));
        repo.save(p);
        service.vigilar();

        avisados(1);
    }

    @Test
    @DisplayName("Una venta ya pedida que sigue fallando no avisa; cuando sale, sí (#187)")
    void announces_a_retried_sell_when_it_closes() {
        senal("BUY", "50000");
        exchange.rechaza = true;
        senal("SELL", "50000");
        service.vigilar();
        avisados(0);

        exchange.rechaza = false;
        service.vigilar();

        avisados(1);
    }

    @Test
    @DisplayName("Pedir la salida avisa aunque la venta aún no salga (#187)")
    void announces_a_requested_exit() {
        exchange.rechazaStop = true;
        senal("BUY", "50000");
        exchange.precio = new BigDecimal("44000");
        exchange.rechaza = true;

        service.vigilar();

        assertTrue(unica().isAbierta());
        avisados(1);
    }

    @Test
    @DisplayName("El repaso avisa sin tener cogida la estrategia: quien escucha puede esperar a otro hilo (#187)")
    void announces_outside_the_lock() {
        List<Boolean> libre = new ArrayList<>();
        service = new RealTradingService(cuentas, instancias, posiciones, new ProcessedSignalRegistry(), () -> exchange,
                new TransactionTemplate(transacciones),
                aviso -> libre.add(otroHiloPuedeOperar()), new BigDecimal("50"), new BigDecimal("10"));
        senal("BUY", "50000");
        exchange.saltaElStop("1");

        service.vigilar();

        assertEquals(List.of(true), libre);
    }

    private boolean otroHiloPuedeOperar() {
        try {
            CompletableFuture.runAsync(() -> senal("SELL", "45000")).get(3, TimeUnit.SECONDS);
            return true;
        } catch (InterruptedException | ExecutionException | TimeoutException e) {
            return false;
        }
    }

    /** Exchange en memoria: ejecuta a {@code precio}, cobra un 0,25 % en euros y retiene lo que hay en el stop. */
    private static final class Falso implements ExchangePort {

        private final Map<String, BigDecimal> libre = new HashMap<>(Map.of("EUR", new BigDecimal("50"), "BTC", BigDecimal.ZERO));
        private final Map<UUID, Orden> ordenes = new LinkedHashMap<>();
        private final Map<UUID, BigDecimal> retenido = new HashMap<>();
        private String nombre = "falso";
        private String monedaComision = "EUR";
        private BigDecimal precio = new BigDecimal("50000");
        private BigDecimal minimo = new BigDecimal("5");
        private BigDecimal gastado = BigDecimal.ZERO;
        private int compras;
        private int ventas;
        private BigDecimal vendidas = BigDecimal.ZERO;
        private boolean pierdeRespuesta;
        private boolean noLlega;
        private boolean rechaza;
        private boolean rechazaStop;
        private boolean stopInvisible;
        private boolean sinPrecio;
        /** La hora que dan las órdenes que venden. */
        private Instant hora;

        @Override
        public String nombre() {
            return nombre;
        }

        @Override
        public Reglas reglas(String base) {
            sinTransaccion();
            return new Reglas(new BigDecimal("0.00001"), minimo, 8, BigDecimal.ONE);
        }

        @Override
        public BigDecimal precio(String base) {
            sinTransaccion();
            if (sinPrecio) {
                throw new ExchangeException("sin precio");
            }
            return precio;
        }

        @Override
        public Map<String, BigDecimal> saldos() {
            return Map.copyOf(libre);
        }

        @Override
        public Orden comprar(String base, BigDecimal euros, UUID id) {
            antes(rechaza);
            compras++;
            gastado = gastado.add(euros);
            BigDecimal unidades = euros.divide(precio, 8, RoundingMode.DOWN);
            mover("EUR", euros.add(comisionEnEuros(euros)).negate());
            // En la moneda comprada, la comisión sale de las unidades recibidas.
            boolean enBase = base.equals(monedaComision);
            BigDecimal comision = enBase ? comision(unidades).setScale(8, RoundingMode.DOWN) : comision(euros);
            mover(base, enBase ? unidades.subtract(comision) : unidades);
            return despues(new Orden(id, Estado.EJECUTADA, unidades, euros, comision, monedaComision, null));
        }

        @Override
        public Orden vender(String base, BigDecimal unidades, UUID id) {
            antes(rechaza || unidades.multiply(precio).compareTo(minimo) < 0);
            ventas++;
            vendidas = vendidas.add(unidades);
            mover(base, unidades.negate());
            return despues(cobrar(id, Estado.EJECUTADA, unidades, precio));
        }

        @Override
        public Orden ponerStop(String base, BigDecimal unidades, BigDecimal stop, UUID id) {
            antes(rechazaStop);
            mover(base, unidades.negate());
            retenido.put(id, unidades);
            pierdeRespuesta |= stopInvisible;
            return despues(new Orden(id, Estado.ABIERTA, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, "EUR", null));
        }

        @Override
        public Optional<Orden> buscar(String base, UUID id) {
            sinTransaccion();
            return Optional.ofNullable(ordenes.get(id)).filter(o -> !stopInvisible || o.estado() != Estado.ABIERTA);
        }

        @Override
        public void cancelar(String base, UUID id) {
            sinTransaccion();
            cancelar(id);
        }

        private void cancelar(UUID id) {
            mover("BTC", retenido.remove(id));
            ordenes.put(id, new Orden(id, Estado.CANCELADA, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, "EUR", null));
        }

        void cancelarTodo() {
            List.copyOf(retenido.keySet()).forEach(this::cancelar);
        }

        /** Se ejecuta esa fracción del stop; si no es entera, el resto se cancela. */
        void saltaElStop(String fraccion) {
            UUID id = retenido.keySet().iterator().next();
            BigDecimal total = retenido.remove(id);
            BigDecimal vendido = total.multiply(new BigDecimal(fraccion)).setScale(8, RoundingMode.DOWN);
            mover("BTC", total.subtract(vendido));
            boolean entero = vendido.compareTo(total) == 0;
            ordenes.put(id, cobrar(id, entero ? Estado.EJECUTADA : Estado.CANCELADA, vendido, new BigDecimal("45000")));
        }

        void retirar(String moneda, String cantidad) {
            mover(moneda, new BigDecimal(cantidad).negate());
        }

        BigDecimal retenidas() {
            return retenido.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        }

        long vivas() {
            return ordenes.values().stream().filter(o -> o.estado() == Estado.ABIERTA).count();
        }

        private Orden cobrar(UUID id, Estado estado, BigDecimal unidades, BigDecimal a) {
            BigDecimal euros = unidades.multiply(a);
            // Quien cobra la compra en la moneda comprada cobra la venta en euros: es lo que se recibe.
            String moneda = "BTC".equals(monedaComision) ? "EUR" : monedaComision;
            mover("EUR", "EUR".equals(moneda) ? euros.subtract(comision(euros)) : euros);
            return new Orden(id, estado, unidades, euros, comision(euros), moneda, hora);
        }

        /** Lo que la comisión mueve del saldo en euros: nada si se cobra en otra moneda. */
        private BigDecimal comisionEnEuros(BigDecimal euros) {
            return "EUR".equals(monedaComision) ? comision(euros) : BigDecimal.ZERO;
        }

        private static BigDecimal comision(BigDecimal euros) {
            return euros.multiply(new BigDecimal("0.0025"));
        }

        private void mover(String moneda, BigDecimal cantidad) {
            BigDecimal queda = libre.get(moneda).add(cantidad);
            if (queda.signum() < 0) {
                throw new ExchangeException("saldo insuficiente de " + moneda);
            }
            libre.put(moneda, queda);
        }

        private void antes(boolean rechazada) {
            sinTransaccion();
            if (rechazada) {
                throw new ExchangeException("rechazada");
            }
            if (noLlega) {
                throw new ExchangeException("sin red", true, null);
            }
        }

        private Orden despues(Orden orden) {
            ordenes.put(orden.id(), orden);
            if (pierdeRespuesta) {
                pierdeRespuesta = false;
                throw new ExchangeException("respuesta perdida", true, null);
            }
            return orden;
        }

        private static void sinTransaccion() {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive(),
                    "nunca se habla con el exchange con filas bloqueadas");
        }
    }
}
