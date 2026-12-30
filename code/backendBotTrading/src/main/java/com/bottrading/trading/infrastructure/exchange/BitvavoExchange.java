package com.bottrading.trading.infrastructure.exchange;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;

/** Bitvavo (docs.bitvavo.com). El stop es a mercado. */
final class BitvavoExchange extends ExchangeRest {

    static final String URL = "https://api.bitvavo.com";
    /** Bitvavo exige identificar quién opera; un único bot, un único número. */
    private static final int OPERADOR = 1;

    BitvavoExchange(String url, String clave, String secreto) {
        super(url, clave, secreto);
    }

    @Override
    public String nombre() {
        return "Bitvavo";
    }

    @Override
    Map<String, String> firmar(String clave, String secreto, long ahora, String metodo, String ruta, String cuerpo) {
        String mensaje = ahora + metodo + ruta + (cuerpo == null ? "" : cuerpo);
        return Map.of("Bitvavo-Access-Key", clave,
                "Bitvavo-Access-Timestamp", String.valueOf(ahora),
                "Bitvavo-Access-Signature",
                HexFormat.of().formatHex(hmac("HmacSHA256", secreto, mensaje.getBytes(StandardCharsets.UTF_8))));
    }

    @Override
    String error(JsonNode respuesta) {
        return respuesta.path("errorCode").asText() + " " + respuesta.path("error").asText();
    }

    @Override
    public Reglas reglas(String base) {
        JsonNode m = publica("/v2/markets?market=" + base + "-EUR");
        return new Reglas(numero(m.path("minOrderInBaseAsset")), numero(m.path("minOrderInQuoteAsset")),
                m.path("quantityDecimals").asInt(), numero(m.path("tickSize")));
    }

    @Override
    public BigDecimal precio(String base) {
        return precioValido(base, publica("/v2/ticker/price?market=" + base + "-EUR").path("price"));
    }

    @Override
    public Map<String, BigDecimal> saldos() {
        Map<String, BigDecimal> saldos = new HashMap<>();
        privada("GET", "/v2/balance", null)
                .forEach(s -> saldos.put(s.path("symbol").asText(), numero(s.path("available"))));
        return saldos;
    }

    @Override
    JsonNode crearCompra(String base, BigDecimal euros, UUID id) {
        return crear(base, "buy", "market", id, Map.of("amountQuote", euros.toPlainString()));
    }

    @Override
    JsonNode crearVenta(String base, BigDecimal unidades, UUID id) {
        return crear(base, "sell", "market", id, Map.of("amount", unidades.toPlainString()));
    }

    @Override
    JsonNode crearStop(String base, BigDecimal unidades, BigDecimal precio, Reglas reglas, UUID id) {
        return crear(base, "sell", "stopLoss", id, Map.of("amount", unidades.toPlainString(),
                "triggerAmount", precio.toPlainString(), "triggerType", "price", "triggerReference", "lastTrade"));
    }

    private JsonNode crear(String base, String lado, String tipo, UUID id, Map<String, Object> campos) {
        Map<String, Object> orden = new HashMap<>(campos);
        orden.put("market", base + "-EUR");
        orden.put("side", lado);
        orden.put("orderType", tipo);
        orden.put("operatorId", OPERADOR);
        orden.put("clientOrderId", id.toString());
        return privada("POST", "/v2/order", orden);
    }

    @Override
    JsonNode leer(String base, UUID id) {
        try {
            return privada("GET", "/v2/order?market=" + base + "-EUR&clientOrderId=" + id, null);
        } catch (RechazoException e) {
            if (e.estado == 404) {
                return null;
            }
            throw e;
        }
    }

    @Override
    void borrar(String base, UUID id, String idExchange) {
        privada("DELETE", "/v2/order?market=" + base + "-EUR&orderId=" + idExchange + "&operatorId=" + OPERADOR, null);
    }

    @Override
    String idExchange(JsonNode orden) {
        return orden.path("orderId").asText();
    }

    @Override
    Orden traducir(UUID id, JsonNode o) {
        // Los exchanges añaden estados (canceledAuction, canceledIOC...): todo lo que empieza por canceled lo es.
        String estado = o.path("status").asText();
        Estado e = "filled".equals(estado) ? Estado.EJECUTADA
                : estado.startsWith("canceled") || "expired".equals(estado) || "rejected".equals(estado)
                        ? Estado.CANCELADA : Estado.ABIERTA;
        return new Orden(id, e, numero(o.path("filledAmount")), numero(o.path("filledAmountQuote")),
                numero(o.path("feePaid")), o.path("feeCurrency").asText(), hora(o.path("updated")));
    }

    /** Milisegundos desde 1970. Es un dato secundario: si falta o no es un número, no se rompe la venta. */
    private static Instant hora(JsonNode nodo) {
        return nodo.canConvertToLong() ? Instant.ofEpochMilli(nodo.asLong()) : null;
    }
}
