package com.bottrading.trading.infrastructure.exchange;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import com.bottrading.shared.exceptions.ExchangeException;
import com.bottrading.trading.application.port.out.ExchangePort;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * Lo común a los exchanges: enviar, comprobar mínimos y no repetir nunca una orden a ciegas.
 *
 * <p>Cada orden y su respuesta quedan en el log. Las cabeceras no se registran nunca: llevan la clave y la firma.
 */
@Slf4j
abstract class ExchangeRest implements ExchangePort {

    private static final Duration TIMEOUT = Duration.ofSeconds(15);
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    /** Uno para todas las conexiones: cada HttpClient tiene su propio hilo. */
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();

    private final String url;
    private final String clave;
    private final String secreto;

    ExchangeRest(String url, String clave, String secreto) {
        this.url = url;
        this.clave = clave;
        this.secreto = secreto;
    }

    /** Cabeceras de autenticación; {@code ruta} incluye los parámetros y {@code cuerpo} es null si no hay. */
    abstract Map<String, String> firmar(String clave, String secreto, long ahora, String metodo, String ruta,
            String cuerpo);

    /** Código y mensaje del error que devuelve el exchange. */
    abstract String error(JsonNode respuesta);

    abstract JsonNode crearCompra(String base, BigDecimal euros, UUID id);

    abstract JsonNode crearVenta(String base, BigDecimal unidades, UUID id);

    abstract JsonNode crearStop(String base, BigDecimal unidades, BigDecimal precio, Reglas reglas, UUID id);

    /** La orden tal como la da el exchange, o null si no existe. */
    abstract JsonNode leer(String base, UUID id);

    abstract void borrar(String base, UUID id, String idExchange);

    abstract Orden traducir(UUID id, JsonNode orden);

    abstract String idExchange(JsonNode orden);

    @Override
    public Orden comprar(String base, BigDecimal euros, UUID id) {
        BigDecimal importe = euros.setScale(2, RoundingMode.DOWN);
        BigDecimal minimo = reglas(base).minEuros();
        if (importe.compareTo(minimo) < 0) {
            throw new ExchangeException("Compra de " + importe + " EUR por debajo del mínimo de " + minimo);
        }
        return enviar(base, id, () -> crearCompra(base, importe, id));
    }

    @Override
    public Orden vender(String base, BigDecimal unidades, UUID id) {
        BigDecimal cantidad = ajustar(base, unidades, reglas(base));
        return enviar(base, id, () -> crearVenta(base, cantidad, id));
    }

    @Override
    public Orden ponerStop(String base, BigDecimal unidades, BigDecimal precio, UUID id) {
        Reglas reglas = reglas(base);
        BigDecimal cantidad = ajustar(base, unidades, reglas);
        BigDecimal stop = alTick(precio, reglas);
        return enviar(base, id, () -> crearStop(base, cantidad, stop, reglas, id));
    }

    @Override
    public Optional<Orden> buscar(String base, UUID id) {
        JsonNode respuesta = leer(base, id);
        if (respuesta == null) {
            return Optional.empty();
        }
        Orden orden = traducir(id, respuesta);
        // Abierta no: el repaso consulta cada stop cada 30 s y llenaría el log.
        if (orden.estado() != Estado.ABIERTA) {
            log.info("{} da la orden {}: {}", nombre(), id, respuesta);
        }
        return Optional.of(orden);
    }

    @Override
    public void cancelar(String base, UUID id) {
        JsonNode orden = leer(base, id);
        if (orden == null) {
            throw new ExchangeException(nombre() + ": no existe la orden " + id);
        }
        borrar(base, id, idExchange(orden));
    }

    static BigDecimal alTick(BigDecimal precio, Reglas reglas) {
        BigDecimal tick = reglas.tick().stripTrailingZeros();
        // Con la escala justa: un precio con decimales de más se rechaza por precisión.
        return precio.divideToIntegralValue(tick).multiply(tick).setScale(Math.max(0, tick.scale()));
    }

    private static BigDecimal ajustar(String base, BigDecimal unidades, Reglas reglas) {
        // Siempre hacia abajo: redondear al alza pediría vender más de lo que hay.
        BigDecimal cantidad = unidades.setScale(reglas.decimales(), RoundingMode.DOWN);
        if (cantidad.compareTo(reglas.minUnidades()) < 0) {
            throw new ExchangeException("Orden de " + cantidad.toPlainString() + " " + base
                    + " por debajo del mínimo de " + reglas.minUnidades().toPlainString());
        }
        return cantidad;
    }

    private Orden enviar(String base, UUID id, Supplier<JsonNode> envio) {
        try {
            return traducir(id, envio.get());
        } catch (ExchangeException e) {
            if (!e.isIncierta()) {
                throw e;
            }
            // Pudo ejecutarse aunque la respuesta se perdiera. Si tampoco aparece, sigue siendo incierta.
            try {
                return buscar(base, id).orElseThrow(() -> e);
            } catch (ExchangeException otra) {
                if (otra != e) {
                    e.addSuppressed(otra);
                }
                throw e;
            }
        }
    }

    JsonNode publica(String ruta) {
        return pedir("GET", ruta, null, Map.of());
    }

    JsonNode privada(String metodo, String ruta, Map<String, ?> cuerpo) {
        try {
            String json = cuerpo == null ? null : JSON.writeValueAsString(cuerpo);
            Map<String, String> cabeceras = firmar(clave, secreto, System.currentTimeMillis(), metodo, ruta, json);
            if (!"GET".equals(metodo)) {
                log.info("{} envía {} {} {}", nombre(), metodo, ruta, json == null ? "" : json);
            }
            return pedir(metodo, ruta, json, cabeceras);
        } catch (JsonProcessingException e) {
            throw new ExchangeException("No se pudo preparar la petición", false, e);
        } catch (ExchangeException e) {
            if (e.isIncierta()) { // solo puede serlo un envío
                log.warn("{}: respuesta perdida a {} {}, no se sabe si se hizo: {}", nombre(), metodo, ruta,
                        e.getMessage(), e.getCause());
            }
            throw e;
        }
    }

    private JsonNode pedir(String metodo, String ruta, String cuerpo, Map<String, String> cabeceras) {
        boolean cambiaAlgo = !"GET".equals(metodo);
        HttpRequest.Builder peticion = HttpRequest.newBuilder(URI.create(url + ruta)).timeout(TIMEOUT)
                .header("Accept", "application/json")
                .method(metodo, cuerpo == null ? BodyPublishers.noBody() : BodyPublishers.ofString(cuerpo));
        if (cuerpo != null) {
            peticion.header("Content-Type", "application/json");
        }
        cabeceras.forEach(peticion::header);
        try {
            HttpResponse<String> respuesta = HTTP.send(peticion.build(), BodyHandlers.ofString());
            int estado = respuesta.statusCode();
            if (cambiaAlgo) { // antes de interpretarla: un cuerpo ilegible también tiene que verse
                log.info("{} contesta a {} {}: HTTP {} {}", nombre(), metodo, ruta, estado, respuesta.body());
            }
            if (estado >= 500) {
                throw new ExchangeException(nombre() + " no responde bien (HTTP " + estado + ")", cambiaAlgo, null);
            }
            JsonNode json = JSON.readTree(respuesta.body());
            if (estado >= 400) {
                throw new RechazoException(nombre() + " rechaza la petición (HTTP " + estado + "): " + error(json),
                        estado);
            }
            return json;
        } catch (IOException e) { // red caída, timeout o un cuerpo que no es JSON
            throw new ExchangeException("Sin respuesta válida de " + nombre(), cambiaAlgo, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ExchangeException("Petición a " + nombre() + " interrumpida", cambiaAlgo, e);
        }
    }

    static byte[] hmac(String algoritmo, String secreto, byte[] mensaje) {
        try {
            Mac mac = Mac.getInstance(algoritmo);
            mac.init(new SecretKeySpec(secreto.getBytes(StandardCharsets.UTF_8), algoritmo));
            return mac.doFinal(mensaje);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(algoritmo + " no disponible", e);
        }
    }

    /** Un precio que falta no puede pasar por cero: parecería que el mercado se ha hundido. */
    BigDecimal precioValido(String base, JsonNode nodo) {
        BigDecimal precio = numero(nodo);
        if (precio.signum() <= 0) {
            throw new ExchangeException(nombre() + " no da el precio de " + base);
        }
        return precio;
    }

    static BigDecimal numero(JsonNode nodo) {
        return nodo.isMissingNode() || nodo.isNull() ? BigDecimal.ZERO : new BigDecimal(nodo.asText());
    }

    /** El exchange entendió la petición y la rechazó: seguro que no hizo nada. */
    static final class RechazoException extends ExchangeException {
        final int estado;

        RechazoException(String mensaje, int estado) {
            super(mensaje);
            this.estado = estado;
        }
    }
}
