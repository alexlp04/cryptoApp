package com.bottrading.trading.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.bottrading.shared.exceptions.ExchangeException;
import com.bottrading.shared.exceptions.ValidationException;
import com.bottrading.strategy.domain.EstadoEstrategia;
import com.bottrading.strategy.domain.InstanciaEstrategia;
import com.bottrading.strategy.domain.InstanciaEstrategiaRepository;
import com.bottrading.trading.application.port.out.ExchangePort;
import com.bottrading.trading.application.port.out.ExchangePort.Estado;

/** La prueba con orden real, contra un exchange en memoria: lo que importa es acabar sin monedas de la prueba. */
class PruebaExchangeTest {

    private final List<String> out = new ArrayList<>();
    private final Banco banco = new Banco(out);

    private boolean probar() {
        PruebaExchange prueba = new PruebaExchange(banco, "BTC", out::add, 0);
        return prueba.ejecutar(prueba.preparar());
    }

    private String pantalla() {
        return String.join("\n", out);
    }

    private void contiene(String texto) {
        assertTrue(pantalla().contains(texto), () -> "falta '" + texto + "' en:\n" + pantalla());
    }

    private static void igual(String esperado, BigDecimal real) {
        assertEquals(0, new BigDecimal(esperado).compareTo(real), () -> esperado + " != " + real + "");
    }

    private void acabaSinMonedasDeLaPrueba(String antes) {
        igual(antes, banco.libre.get("BTC"));
        assertTrue(banco.retenido.isEmpty(), "no queda ningún stop puesto");
    }

    @ParameterizedTest
    @ValueSource(strings = {"EUR", "BTC"})
    @DisplayName("prueba completa, con la comisión en euros o en la moneda")
    void completa(String moneda) {
        banco.monedaComision = moneda;

        assertTrue(probar(), this::pantalla);

        assertEquals(List.of("comprar", "stop", "cancelar", "vender"), banco.envios);
        acabaSinMonedasDeLaPrueba("0");
        assertFalse(pantalla().contains("REVISAR"), pantalla());
        contiene("ha costado");
    }

    @Test
    @DisplayName("prepara el mínimo más un 30 % y el coste de dos comisiones, sin enviar nada")
    void preparar() {
        PruebaExchange.Plan plan = new PruebaExchange(banco, "BTC", out::add, 0).preparar();

        igual("6.50", plan.euros());
        igual("0.0325", plan.costeAproximado());
        assertTrue(banco.envios.isEmpty());
    }

    @Test
    @DisplayName("si el mínimo manda en unidades, se usa su valor en euros; más de 10 EUR no sigue")
    void tope() {
        banco.minUnidades = new BigDecimal("0.00014");
        igual("9.10", new PruebaExchange(banco, "BTC", out::add, 0).preparar().euros());

        banco.minUnidades = new BigDecimal("0.0002");
        ValidationException e = assertThrows(ValidationException.class, this::probar);
        assertTrue(e.getMessage().contains("13.00") && e.getMessage().contains("10"), e.getMessage());
        assertTrue(banco.envios.isEmpty());
    }

    @Test
    @DisplayName("hace falta el importe más un 1 %")
    void saldo_justo() {
        banco.libre.put("EUR", new BigDecimal("6.56"));
        ValidationException e = assertThrows(ValidationException.class, this::probar);
        assertTrue(e.getMessage().contains("6.56") && e.getMessage().contains("6.565"), e.getMessage());

        banco.libre.put("EUR", new BigDecimal("6.565"));
        assertTrue(probar(), this::pantalla);
    }

    @ParameterizedTest
    @ValueSource(strings = {"EUR", "BTC"})
    @DisplayName("comisión mal contada: REVISAR, y aun así no quedan monedas de más vendidas")
    void comision_mal_contada(String dice) {
        banco.libre.put("BTC", BigDecimal.ONE);
        banco.monedaComision = dice;
        banco.comisionDeVerdad = "EUR".equals(dice) ? "BTC" : "EUR";

        assertFalse(probar());

        contiene("REVISAR");
        assertEquals("vender", banco.envios.get(banco.envios.size() - 1));
        assertTrue(banco.libre.get("BTC").compareTo(BigDecimal.ONE) >= 0, "no vende monedas del usuario");
        assertTrue(banco.libre.get("BTC").compareTo(new BigDecimal("1.000001")) < 0, "vende lo de la prueba");
    }

    @Test
    @DisplayName("las monedas que ya había quedan intactas")
    void monedas_previas() {
        banco.libre.put("BTC", new BigDecimal("0.5"));

        assertTrue(probar(), this::pantalla);

        acabaSinMonedasDeLaPrueba("0.5");
    }

    @Test
    @DisplayName("compra rechazada: no se envía nada más")
    void compra_rechazada() {
        banco.rechazaCompra = true;

        assertFalse(probar());

        assertEquals(List.of("comprar"), banco.envios);
        contiene("No se ha comprado nada");
    }

    @Test
    @DisplayName("compra de respuesta perdida: no se repite, y se acaba vendiendo")
    void compra_perdida() {
        banco.pierdeCompra = true;

        assertFalse(probar(), "se recupera, pero queda marcado");
        contiene("REVISAR");

        assertEquals(List.of("comprar", "stop", "cancelar", "vender"), banco.envios);
        acabaSinMonedasDeLaPrueba("0");
    }

    @Test
    @DisplayName("compra que llega pero no se encuentra: se vende lo que haya subido el saldo")
    void compra_invisible() {
        banco.libre.put("BTC", BigDecimal.ONE);
        banco.pierdeCompra = true;
        banco.compraInvisible = true;

        assertFalse(probar());

        assertEquals(List.of("comprar", "vender"), banco.envios);
        acabaSinMonedasDeLaPrueba("1");
    }

    @Test
    @DisplayName("compra invisible cuyo saldo aparece al final: es de la prueba, y no se repite")
    void compra_que_aparece_tarde() {
        banco.pierdeCompra = true;
        banco.compraInvisible = true;
        banco.retrasoSaldo = 10; // las consultas que se hacen antes de darla por no confirmada

        assertFalse(probar());

        assertEquals(List.of("comprar"), banco.envios);
        contiene("QUEDAN 0.00013 BTC");
        contiene("compra " + banco.ids.get(0));
        assertFalse(pantalla().contains("ajeno"), pantalla());
        assertFalse(pantalla().contains("No consta ninguna compra"), pantalla());
    }

    @Test
    @DisplayName("compra que nunca llegó: no se repite ni se vende nada")
    void compra_no_llega() {
        banco.libre.put("BTC", BigDecimal.ONE);
        banco.compraNoLlega = true;

        assertFalse(probar());

        assertEquals(List.of("comprar"), banco.envios);
        igual("1", banco.libre.get("BTC"));
        contiene("No consta ninguna compra");
    }

    @Test
    @DisplayName("stop rechazado: se vende")
    void stop_rechazado() {
        banco.rechazaStop = true;

        assertFalse(probar());

        assertEquals(List.of("comprar", "stop", "vender"), banco.envios);
        acabaSinMonedasDeLaPrueba("0");
    }

    @Test
    @DisplayName("stop de respuesta perdida: se encuentra, se cancela y todo sigue")
    void stop_perdido() {
        banco.pierdeStop = true;

        assertFalse(probar(), "se recupera, pero queda marcado");
        contiene("REVISAR");

        acabaSinMonedasDeLaPrueba("0");
    }

    @Test
    @DisplayName("la cancelación falla una vez: se reintenta y se vende")
    void cancelacion_fallida() {
        banco.fallosCancelar = 1;

        assertFalse(probar());

        assertEquals(List.of("comprar", "stop", "cancelar", "cancelar", "vender"), banco.envios);
        acabaSinMonedasDeLaPrueba("0");
    }

    @Test
    @DisplayName("la cancelación falla siempre: dice cuántas monedas quedan y los ids, y no vende las del usuario")
    void cancelacion_imposible() {
        banco.libre.put("BTC", BigDecimal.ONE);
        banco.fallosCancelar = 99;

        assertFalse(probar());

        assertFalse(banco.envios.contains("vender"));
        igual("1", banco.libre.get("BTC"));
        contiene("QUEDAN 0.00013 BTC");
        contiene("en la web de Bitvavo");
        banco.ids.forEach(id -> contiene(id.toString()));
    }

    @Test
    @DisplayName("el stop salta: no se intenta vender lo que ya no hay")
    void stop_salta() {
        banco.libre.put("BTC", BigDecimal.ONE);
        banco.saltaStop = true;

        assertFalse(probar());

        assertFalse(banco.envios.contains("vender"));
        igual("1", banco.libre.get("BTC"));
        contiene("El stop ha saltado");
    }

    @Test
    @DisplayName("venta rechazada una vez: se reintenta con otro id")
    void venta_rechazada_una_vez() {
        banco.rechazosVenta = 1;

        assertFalse(probar(), "se recupera, pero queda marcado");
        contiene("REVISAR");

        assertEquals(List.of("comprar", "stop", "cancelar", "vender", "vender"), banco.envios);
        assertEquals(banco.ids.size(), banco.ids.stream().distinct().count());
        acabaSinMonedasDeLaPrueba("0");
    }

    @Test
    @DisplayName("venta rechazada siempre: tres intentos y dice qué queda")
    void venta_rechazada_siempre() {
        banco.rechazosVenta = 99;

        assertFalse(probar());

        assertEquals(3, banco.envios.stream().filter("vender"::equals).count());
        contiene("QUEDAN 0.00013 BTC");
        banco.ids.forEach(id -> contiene(id.toString()));
    }

    @Test
    @DisplayName("venta de respuesta perdida y sin rastro: se decide por el saldo, sin reenviar")
    void venta_perdida() {
        banco.pierdeVenta = true;
        banco.ventaInvisible = true;

        assertFalse(probar());

        assertEquals(1, banco.envios.stream().filter("vender"::equals).count());
        acabaSinMonedasDeLaPrueba("0");
        assertFalse(pantalla().contains("QUEDAN"), pantalla());
    }

    @Test
    @DisplayName("venta que nunca llegó: no se reenvía a ciegas y dice qué queda")
    void venta_no_llega() {
        banco.ventaNoLlega = true;

        assertFalse(probar());

        assertEquals(1, banco.envios.stream().filter("vender"::equals).count());
        contiene("QUEDAN 0.00013 BTC");
    }

    @Test
    @DisplayName("el saldo tarda en actualizarse: se espera antes de dar REVISAR")
    void saldo_lento() {
        banco.retrasoSaldo = 5;

        assertTrue(probar(), this::pantalla);

        acabaSinMonedasDeLaPrueba("0");
    }

    @Test
    @DisplayName("sin poder leer saldos ni precio tras comprar: se vende igualmente")
    void saldos_caidos() {
        banco.saldosCaenAlComprar = true;

        assertFalse(probar());

        assertTrue(banco.envios.contains("vender"));
        acabaSinMonedasDeLaPrueba("0");
    }

    @Test
    @DisplayName("sin saldos y con monedas previas, vende de menos antes que tocar las del usuario")
    void saldos_caidos_con_monedas_previas() {
        banco.libre.put("BTC", BigDecimal.ONE);
        banco.saldosCaenAlComprar = true;

        assertFalse(probar());

        assertTrue(banco.envios.contains("vender"));
        assertTrue(banco.libre.get("BTC").compareTo(BigDecimal.ONE) >= 0);
    }

    @Test
    @DisplayName("un fallo inesperado después de comprar acaba vendiendo")
    void fallo_inesperado() {
        banco.revientaStop = true;

        assertFalse(probar());

        acabaSinMonedasDeLaPrueba("0");
    }

    @Test
    @DisplayName("una interrupción no deja la venta sin intentar, y la marca se conserva")
    void interrupcion() {
        banco.interrumpeAlPonerStop = true;

        probar();

        assertTrue(Thread.interrupted(), "conserva la marca");
        acabaSinMonedasDeLaPrueba("0");
    }

    @Test
    @DisplayName("hay estrategias reales si queda alguna sin terminar")
    void estrategias_reales() {
        InstanciaEstrategiaRepository repo = mock(InstanciaEstrategiaRepository.class);
        RealTradingService real = new RealTradingService(null, repo, null, null, null, null, null, BigDecimal.ZERO,
                BigDecimal.TEN);
        assertFalse(real.hayEstrategiasReales());

        when(repo.findByEsRealTrueAndEstadoNot(EstadoEstrategia.TERMINADA))
                .thenReturn(List.of(new InstanciaEstrategia()));
        assertTrue(real.hayEstrategiasReales());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 2})
    @DisplayName("la venta ingresa sin descontar la comisión, o descontándola dos veces: REVISAR aunque sobre saldo")
    void euros_de_la_venta(int vecesLaComision) {
        banco.comisionesAlVender = vecesLaComision;

        assertFalse(probar(), this::pantalla);

        contiene("REVISAR  los euros de la venta");
    }

    @Test
    @DisplayName("el exchange da los euros al céntimo: todo bien")
    void euros_al_centimo() {
        banco.libre.put("EUR", new BigDecimal("50.007"));
        banco.eurosAlCentimo = true;

        assertTrue(probar(), this::pantalla);
    }

    @Test
    @DisplayName("antes de la primera orden los saldos se leen una sola vez")
    void una_lectura_antes_de_comprar() {
        PruebaExchange prueba = new PruebaExchange(banco, "BTC", out::add, 0);
        PruebaExchange.Plan plan = prueba.preparar();
        banco.lecturas = 0;

        prueba.ejecutar(plan);

        assertEquals(1, banco.lecturasAlComprar);
    }

    @Test
    @DisplayName("entran monedas del usuario durante la prueba: se vende solo lo comprado")
    void llegan_monedas_al_cancelar() {
        banco.ingresoAlCancelar = BigDecimal.ONE;

        assertFalse(probar());

        igual("1", banco.libre.get("BTC"));
        avisaDeMonedasAjenas("1");
    }

    @Test
    @DisplayName("entran monedas del usuario y la venta falla: solo queda de la prueba lo comprado")
    void llegan_monedas_y_la_venta_falla() {
        banco.ingresoAlCancelar = BigDecimal.ONE;
        banco.rechazosVenta = 99;

        assertFalse(probar());

        contiene("QUEDAN 0.00013 BTC");
        contiene("el saldo de BTC ha subido 1 BTC por algo ajeno a la prueba");
    }

    private void avisaDeMonedasAjenas(String cantidad) {
        contiene("REVISAR  el saldo de BTC ha subido " + cantidad + " BTC por algo ajeno a la prueba");
        assertFalse(pantalla().contains("QUEDAN"), pantalla());
    }

    @Test
    @DisplayName("compra invisible y a la vez entran monedas: no se vende más de lo que daban esos euros")
    void compra_invisible_con_ingreso() {
        banco.pierdeCompra = true;
        banco.compraInvisible = true;
        banco.ingresoAlComprar = BigDecimal.ONE;

        assertFalse(probar());

        // 6,50 EUR a 50000 con el 2 % de margen son 0.0001326; se compraron 0.00013.
        BigDecimal vendidas = new BigDecimal("1.00013").subtract(banco.libre.get("BTC"));
        assertTrue(vendidas.compareTo(new BigDecimal("0.0001326")) <= 0, () -> "vendidas " + vendidas);
        assertTrue(vendidas.compareTo(new BigDecimal("0.00013")) >= 0, () -> "vendidas " + vendidas);
        avisaDeMonedasAjenas("0.9999974");
    }

    @Test
    @DisplayName("comprado un 3 % más caro de lo que daba el exchange: REVISAR, y se vende")
    void precio_peor() {
        banco.sobreprecio = new BigDecimal("1.03");

        assertFalse(probar());

        contiene("REVISAR  el precio");
        assertEquals("vender", banco.envios.get(banco.envios.size() - 1));
        acabaSinMonedasDeLaPrueba("0");
    }

    @Test
    @DisplayName("compra que sigue abierta sin llenarse: se cancela, y no se vende nada")
    void compra_abierta() {
        banco.compraSinLlenar = true;

        assertFalse(probar());

        assertEquals(List.of("comprar", "cancelar"), banco.envios);
        assertTrue(banco.ordenes.values().stream().allMatch(o -> o.estado() == Estado.CANCELADA));
    }

    @Test
    @DisplayName("la venta se queda a medias las tres veces: dice cuánto queda de verdad")
    void venta_a_medias() {
        banco.ventasAMedias = true;

        assertFalse(probar());

        assertEquals(3, banco.envios.stream().filter("vender"::equals).count());
        igual("0.00001625", banco.libre.get("BTC"));
        contiene("QUEDAN 0.00001625 BTC");
    }

    /** Exchange en memoria. Los ids deben estar en pantalla antes de que llegue la orden. */
    private static final class Banco implements ExchangePort {

        private static final BigDecimal TASA = new BigDecimal("0.0025");

        private final List<String> pantalla;
        private final Map<String, BigDecimal> libre = new HashMap<>(
                Map.of("EUR", new BigDecimal("50"), "BTC", BigDecimal.ZERO));
        private final Map<UUID, Orden> ordenes = new LinkedHashMap<>();
        private final Map<UUID, BigDecimal> retenido = new HashMap<>();
        private final List<String> envios = new ArrayList<>();
        private final List<UUID> ids = new ArrayList<>();
        private final BigDecimal precio = new BigDecimal("50000");
        private BigDecimal minUnidades = new BigDecimal("0.0001");
        private String monedaComision = "EUR";
        /** De dónde sale la comisión de la compra, si no es de donde dice la orden. */
        private String comisionDeVerdad;
        private boolean rechazaCompra;
        private boolean pierdeCompra;
        private boolean compraInvisible;
        private boolean compraNoLlega;
        private boolean rechazaStop;
        private boolean revientaStop;
        private boolean pierdeStop;
        private boolean saltaStop;
        private boolean interrumpeAlPonerStop;
        private int fallosCancelar;
        private int rechazosVenta;
        private boolean pierdeVenta;
        private boolean ventaInvisible;
        private boolean ventaNoLlega;
        private boolean saldosCaenAlComprar;
        private boolean saldosCaidos;
        private int retrasoSaldo;
        private int comisionesAlVender = 1;
        private boolean eurosAlCentimo;
        private int lecturas;
        private int lecturasAlComprar;
        private BigDecimal ingresoAlComprar = BigDecimal.ZERO;
        private BigDecimal ingresoAlCancelar = BigDecimal.ZERO;
        private BigDecimal sobreprecio = BigDecimal.ONE;
        private boolean compraSinLlenar;
        private boolean ventasAMedias;
        private int lecturasViejas;
        private Map<String, BigDecimal> viejo;
        private UUID invisible;

        private Banco(List<String> pantalla) {
            this.pantalla = pantalla;
        }

        @Override
        public String nombre() {
            return "Bitvavo";
        }

        @Override
        public Reglas reglas(String base) {
            return new Reglas(minUnidades, new BigDecimal("5"), 8, BigDecimal.ONE);
        }

        @Override
        public BigDecimal precio(String base) {
            if (saldosCaidos) {
                throw new ExchangeException("sin precio");
            }
            return precio;
        }

        @Override
        public Map<String, BigDecimal> saldos() {
            sinInterrupcion();
            lecturas++;
            if (saldosCaidos) {
                throw new ExchangeException("sin saldos");
            }
            if (lecturasViejas > 0) {
                lecturasViejas--;
                return viejo;
            }
            Map<String, BigDecimal> saldos = new HashMap<>(libre);
            if (eurosAlCentimo) {
                saldos.computeIfPresent("EUR", (moneda, euros) -> euros.setScale(2, RoundingMode.DOWN));
            }
            return saldos;
        }

        @Override
        public Orden comprar(String base, BigDecimal euros, UUID id) {
            lecturasAlComprar = lecturas;
            enviar("comprar", id, rechazaCompra, compraNoLlega);
            anotarSaldo();
            if (compraSinLlenar) {
                return responder(new Orden(id, Estado.ABIERTA, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, "EUR",
                        null), false);
            }
            mover(base, ingresoAlComprar);
            BigDecimal unidades = euros.divide(precio.multiply(sobreprecio), 8, RoundingMode.DOWN);
            boolean enBase = base.equals(comisionDeVerdad == null ? monedaComision : comisionDeVerdad);
            mover(base, enBase ? unidades.subtract(comision(unidades)) : unidades);
            mover("EUR", (enBase ? euros : euros.add(comision(euros))).negate());
            BigDecimal comision = base.equals(monedaComision) ? comision(unidades) : comision(euros);
            saldosCaidos = saldosCaenAlComprar;
            if (compraInvisible) {
                invisible = id;
            }
            return responder(new Orden(id, Estado.EJECUTADA, unidades, euros, comision, monedaComision, null),
                    pierdeCompra);
        }

        @Override
        public Orden vender(String base, BigDecimal unidades, UUID id) {
            enviar("vender", id, rechazosVenta-- > 0, ventaNoLlega);
            anotarSaldo();
            BigDecimal vendidas = ventasAMedias ? unidades.divide(BigDecimal.valueOf(2), 8, RoundingMode.DOWN)
                    : unidades;
            mover(base, vendidas.negate());
            if (ventaInvisible) {
                invisible = id;
            }
            Orden venta = cobrar(id, vendidas, precio);
            if (ventasAMedias) {
                venta = new Orden(id, Estado.CANCELADA, venta.unidades(), venta.euros(), venta.comision(), "EUR", null);
            }
            return responder(venta, pierdeVenta);
        }

        @Override
        public Orden ponerStop(String base, BigDecimal unidades, BigDecimal stop, UUID id) {
            if (revientaStop) {
                throw new IllegalStateException("fallo inesperado");
            }
            enviar("stop", id, rechazaStop, false);
            anotarSaldo();
            mover(base, unidades.negate());
            retenido.put(id, unidades);
            Orden orden = new Orden(id, Estado.ABIERTA, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, "EUR", null);
            ordenes.put(id, orden);
            if (saltaStop) {
                ordenes.put(id, cobrar(id, retenido.remove(id), stop));
            }
            if (interrumpeAlPonerStop) {
                Thread.currentThread().interrupt();
                throw new ExchangeException("interrumpida", true, null);
            }
            return responder(ordenes.get(id), pierdeStop);
        }

        @Override
        public Optional<Orden> buscar(String base, UUID id) {
            sinInterrupcion();
            return id.equals(invisible) ? Optional.empty() : Optional.ofNullable(ordenes.get(id));
        }

        @Override
        public void cancelar(String base, UUID id) {
            sinInterrupcion();
            envios.add("cancelar");
            if (fallosCancelar-- > 0) {
                throw new ExchangeException("no se pudo cancelar");
            }
            mover(base, Optional.ofNullable(retenido.remove(id)).orElse(BigDecimal.ZERO));
            mover(base, ingresoAlCancelar);
            ordenes.put(id,
                    new Orden(id, Estado.CANCELADA, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, "EUR", null));
        }

        private void enviar(String tipo, UUID id, boolean rechazada, boolean noLlega) {
            sinInterrupcion();
            assertTrue(pantalla.stream().anyMatch(l -> l.contains(id.toString())), "id en pantalla antes de " + tipo);
            envios.add(tipo);
            ids.add(id);
            if (rechazada) {
                throw new ExchangeException("rechazada");
            }
            if (noLlega) {
                throw new ExchangeException("sin red", true, null);
            }
        }

        private Orden responder(Orden orden, boolean perdida) {
            ordenes.put(orden.id(), orden);
            if (perdida) {
                throw new ExchangeException("respuesta perdida", true, null);
            }
            return orden;
        }

        private Orden cobrar(UUID id, BigDecimal unidades, BigDecimal a) {
            BigDecimal euros = unidades.multiply(a);
            mover("EUR", euros.subtract(comision(euros).multiply(BigDecimal.valueOf(comisionesAlVender))));
            return new Orden(id, Estado.EJECUTADA, unidades, euros, comision(euros), "EUR", null);
        }

        private void anotarSaldo() {
            viejo = Map.copyOf(libre);
            lecturasViejas = retrasoSaldo;
        }

        private static BigDecimal comision(BigDecimal importe) {
            return importe.multiply(TASA).setScale(8, RoundingMode.DOWN);
        }

        private void mover(String moneda, BigDecimal cantidad) {
            BigDecimal queda = libre.get(moneda).add(cantidad);
            if (queda.signum() < 0) {
                throw new ExchangeException("saldo insuficiente de " + moneda);
            }
            libre.put(moneda, queda);
        }

        /** El cliente HTTP falla al instante si el hilo sigue marcado. */
        private static void sinInterrupcion() {
            if (Thread.currentThread().isInterrupted()) {
                throw new ExchangeException("interrumpida", true, null);
            }
        }
    }
}
