package com.bottrading.trading.infrastructure.exchange;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.bottrading.trading.application.PruebaExchange;
import com.bottrading.trading.application.port.out.ExchangePort;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * La prueba completa por HTTP con los dos adaptadores, contra un exchange de mentira con saldos y órdenes. Bitvavo
 * cobra la comisión en euros y manda los números como texto; Bit2Me, en la moneda al comprar y como números.
 */
@DisplayName("Prueba del exchange por HTTP con los dos adaptadores")
class PruebaExchangeHttpTest {

    private static final BigDecimal PRECIO = new BigDecimal("50000");
    private static final BigDecimal TASA = new BigDecimal("0.0025");
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final class Orden {
        private final String id;
        private String estado;
        private BigDecimal unidades = BigDecimal.ZERO;
        private BigDecimal euros = BigDecimal.ZERO;
        private BigDecimal comision = BigDecimal.ZERO;
        private String moneda = "EUR";
        private BigDecimal retenidas = BigDecimal.ZERO;

        private Orden(String id) {
            this.id = id;
        }
    }

    private final Map<String, BigDecimal> libre = new HashMap<>(
            Map.of("EUR", new BigDecimal("50"), "BTC", new BigDecimal("0.5")));
    private final Map<String, Orden> ordenes = new HashMap<>();
    private HttpServer servidor;
    private boolean bitvavo;

    @BeforeEach
    void arrancar() throws IOException {
        servidor = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        servidor.createContext("/", this::atender);
        servidor.start();
    }

    @AfterEach
    void parar() {
        servidor.stop(0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"bitvavo", "bit2me"})
    @DisplayName("compra, stop, cancelación y venta salen bien y quedan las monedas que había")
    void prueba_completa(String nombre) {
        bitvavo = "bitvavo".equals(nombre);
        String url = "http://127.0.0.1:" + servidor.getAddress().getPort();
        ExchangePort exchange = bitvavo ? new BitvavoExchange(url, "clave", "secreto")
                : new Bit2MeExchange(url, "clave", "secreto");
        List<String> out = new ArrayList<>();
        PruebaExchange prueba = new PruebaExchange(exchange, "BTC", out::add);

        boolean bien = prueba.ejecutar(prueba.preparar());

        String pantalla = String.join("\n", out);
        assertTrue(bien, pantalla);
        assertEquals(0, new BigDecimal("0.5").compareTo(libre.get("BTC")), pantalla);
        assertEquals(3, ordenes.size(), "compra, stop y venta");
    }

    private void atender(HttpExchange peticion) throws IOException {
        String metodo = peticion.getRequestMethod();
        String ruta = peticion.getRequestURI().toString();
        String cuerpo = new String(peticion.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        int estado = 200;
        Object respuesta;
        if (ruta.contains("/markets") || ruta.contains("/market-config")) {
            respuesta = mercado();
        } else if (ruta.contains("/ticker")) {
            respuesta = bitvavo ? Map.of("price", numero(PRECIO)) : List.of(Map.of("close", PRECIO));
        } else if (ruta.contains("/balance")) {
            respuesta = saldos();
        } else if ("POST".equals(metodo)) {
            respuesta = json(crear(leer(cuerpo)));
        } else if ("DELETE".equals(metodo)) {
            cancelar(ruta);
            respuesta = Map.of();
        } else {
            Orden orden = ordenes.get(ruta.substring(ruta.indexOf("clientOrderId=") + "clientOrderId=".length()));
            if (bitvavo) {
                estado = orden == null ? 404 : 200;
                respuesta = orden == null ? Map.of("errorCode", 240, "error", "No order found.") : json(orden);
            } else {
                respuesta = orden == null ? List.of() : List.of(json(orden));
            }
        }
        byte[] bytes = JSON.writeValueAsBytes(respuesta);
        peticion.sendResponseHeaders(estado, bytes.length);
        peticion.getResponseBody().write(bytes);
        peticion.close();
    }

    private static JsonNode leer(String cuerpo) {
        try {
            return JSON.readTree(cuerpo);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private Object mercado() {
        if (bitvavo) {
            return Map.of("minOrderInBaseAsset", "0.0001", "minOrderInQuoteAsset", "5.00", "quantityDecimals", 8,
                    "tickSize", "0.10");
        }
        return List.of(Map.of("minAmount", new BigDecimal("0.0001"), "minOrderSize", 5, "amountPrecision", 8,
                "tickSize", new BigDecimal("0.1")));
    }

    private Object saldos() {
        return libre.entrySet().stream()
                .map(s -> bitvavo ? Map.of("symbol", s.getKey(), "available", numero(s.getValue()))
                        : Map.of("currency", s.getKey(), "balance", s.getValue()))
                .toList();
    }

    private Orden crear(JsonNode pedido) {
        Orden orden = new Orden(pedido.path("clientOrderId").asText());
        ordenes.put(orden.id, orden);
        boolean compra = "buy".equals(pedido.path("side").asText());
        if (!"market".equals(pedido.path("orderType").asText())) {
            orden.estado = bitvavo ? "awaitingTrigger" : "inactive";
            orden.retenidas = new BigDecimal(pedido.path("amount").asText());
            mover("BTC", orden.retenidas.negate());
            return orden;
        }
        orden.estado = "filled";
        if (compra) {
            orden.euros = new BigDecimal(pedido.path(bitvavo ? "amountQuote" : "amount").asText());
            orden.unidades = orden.euros.divide(PRECIO, 8, RoundingMode.DOWN);
            boolean enMoneda = !bitvavo;
            orden.moneda = enMoneda ? "BTC" : "EUR";
            orden.comision = (enMoneda ? orden.unidades : orden.euros).multiply(TASA).setScale(8, RoundingMode.DOWN);
            mover("BTC", enMoneda ? orden.unidades.subtract(orden.comision) : orden.unidades);
            mover("EUR", (enMoneda ? orden.euros : orden.euros.add(orden.comision)).negate());
        } else {
            orden.unidades = new BigDecimal(pedido.path("amount").asText());
            orden.euros = orden.unidades.multiply(PRECIO);
            orden.comision = orden.euros.multiply(TASA);
            mover("BTC", orden.unidades.negate());
            mover("EUR", orden.euros.subtract(orden.comision));
        }
        return orden;
    }

    /** Bitvavo cancela con ?orderId=x&...; Bit2Me con /order/x. El id del exchange es el nuestro. */
    private void cancelar(String ruta) {
        String id = bitvavo ? ruta.replaceAll(".*orderId=([^&]+).*", "$1") : ruta.substring(ruta.lastIndexOf('/') + 1);
        Orden orden = ordenes.get(id);
        orden.estado = bitvavo ? "canceled" : "cancelled";
        mover("BTC", orden.retenidas);
    }

    private Map<String, Object> json(Orden o) {
        if (bitvavo) {
            return Map.of("orderId", o.id, "status", o.estado, "filledAmount", numero(o.unidades),
                    "filledAmountQuote", numero(o.euros), "feePaid", numero(o.comision), "feeCurrency", o.moneda);
        }
        return Map.of("id", o.id, "status", o.estado, "filledAmount", o.unidades, "cost", o.euros,
                "feeAmount", o.comision, "feeCurrency", o.moneda);
    }

    private static String numero(BigDecimal valor) {
        return valor.toPlainString();
    }

    private void mover(String moneda, BigDecimal cantidad) {
        libre.merge(moneda, cantidad, BigDecimal::add);
    }
}
