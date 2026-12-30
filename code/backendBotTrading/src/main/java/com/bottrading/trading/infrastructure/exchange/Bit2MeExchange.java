package com.bottrading.trading.infrastructure.exchange;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import com.bottrading.shared.exceptions.ExchangeException;
import com.fasterxml.jackson.databind.JsonNode;

/** Bit2Me Pro (api.bit2me.com/docs). Opera con el saldo de Pro, no con el de la Wallet. */
final class Bit2MeExchange extends ExchangeRest {

    static final String URL = "https://gateway.bit2me.com";
    private static final String ORDENES = "/v1/trading/order";
    /**
     * shortcut: Bit2Me no tiene stop a mercado; al saltar vende con un límite un 5 % por debajo. Si el precio
     * salta más que eso de golpe no se vende: quien vigile la posición debe venderla a mercado.
     */
    private static final BigDecimal MARGEN_STOP = new BigDecimal("0.95");

    Bit2MeExchange(String url, String clave, String secreto) {
        super(url, clave, secreto);
    }

    @Override
    public String nombre() {
        return "Bit2Me";
    }

    @Override
    Map<String, String> firmar(String clave, String secreto, long ahora, String metodo, String ruta, String cuerpo) {
        String mensaje = ahora + ":" + ruta + (cuerpo == null ? "" : ":" + cuerpo);
        try {
            byte[] resumen = MessageDigest.getInstance("SHA-256").digest(mensaje.getBytes(StandardCharsets.UTF_8));
            return Map.of("x-api-key", clave,
                    "x-nonce", String.valueOf(ahora),
                    "api-signature", Base64.getEncoder().encodeToString(hmac("HmacSHA512", secreto, resumen)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 no disponible", e);
        }
    }

    @Override
    String error(JsonNode respuesta) {
        return (respuesta.at("/errorPayload/code").asText() + " " + respuesta.path("message").asText()
                + respuesta.path("description").asText()).trim();
    }

    @Override
    public Reglas reglas(String base) {
        JsonNode m = publica("/v2/trading/market-config?symbol=" + base + "/EUR").path(0);
        if (m.isMissingNode()) { // un par que no existe da una lista vacía, no un error
            throw new ExchangeException("Bit2Me no tiene el par " + base + "/EUR");
        }
        return new Reglas(numero(m.path("minAmount")), numero(m.path("minOrderSize")),
                m.path("amountPrecision").asInt(), numero(m.path("tickSize")));
    }

    @Override
    public BigDecimal precio(String base) {
        return precioValido(base, publica("/v2/trading/tickers?symbol=" + base + "/EUR").path(0).path("close"));
    }

    @Override
    public Map<String, BigDecimal> saldos() {
        Map<String, BigDecimal> saldos = new HashMap<>();
        // "balance" es lo disponible; lo retenido en órdenes va aparte, en "blockedBalance".
        privada("GET", "/v1/trading/wallet/balance", null)
                .forEach(s -> saldos.put(s.path("currency").asText(), numero(s.path("balance"))));
        return saldos;
    }

    @Override
    JsonNode crearCompra(String base, BigDecimal euros, UUID id) {
        return crear(base, "buy", "market", id, Map.of("amount", euros.toPlainString(), "amountInQuote", true));
    }

    @Override
    JsonNode crearVenta(String base, BigDecimal unidades, UUID id) {
        return crear(base, "sell", "market", id, Map.of("amount", unidades.toPlainString()));
    }

    @Override
    JsonNode crearStop(String base, BigDecimal unidades, BigDecimal precio, Reglas reglas, UUID id) {
        return crear(base, "sell", "stop-limit", id, Map.of("amount", unidades.toPlainString(),
                "stopPrice", precio.toPlainString(),
                "price", alTick(precio.multiply(MARGEN_STOP), reglas).toPlainString()));
    }

    private JsonNode crear(String base, String lado, String tipo, UUID id, Map<String, Object> campos) {
        Map<String, Object> orden = new HashMap<>(campos);
        orden.put("symbol", base + "/EUR");
        orden.put("side", lado);
        orden.put("orderType", tipo);
        orden.put("clientOrderId", id.toString());
        return privada("POST", ORDENES, orden);
    }

    @Override
    JsonNode leer(String base, UUID id) {
        return privada("GET", ORDENES + "?clientOrderId=" + id, null).get(0);
    }

    @Override
    void borrar(String base, UUID id, String idExchange) {
        privada("DELETE", ORDENES + "/" + idExchange, null);
    }

    @Override
    String idExchange(JsonNode orden) {
        return orden.path("id").asText();
    }

    @Override
    Orden traducir(UUID id, JsonNode o) {
        Estado e = switch (o.path("status").asText()) {
            case "filled" -> Estado.EJECUTADA;
            case "cancelled" -> Estado.CANCELADA;
            default -> Estado.ABIERTA; // open, o inactive: un stop esperando su precio
        };
        return new Orden(id, e, numero(o.path("filledAmount")), numero(o.path("cost")),
                numero(o.path("feeAmount")), o.path("feeCurrency").asText(), hora(o.path("updatedAt")));
    }

    /** ISO 8601. Es un dato secundario: si falta o no se entiende, no se rompe la venta. */
    private static Instant hora(JsonNode nodo) {
        try {
            return Instant.parse(nodo.asText());
        } catch (DateTimeParseException e) {
            return null;
        }
    }
}
