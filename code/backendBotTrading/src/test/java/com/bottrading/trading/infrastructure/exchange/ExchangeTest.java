package com.bottrading.trading.infrastructure.exchange;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import com.bottrading.shared.exceptions.EnvironmentConfigException;
import com.bottrading.shared.exceptions.ExchangeException;
import com.bottrading.trading.application.port.out.ExchangePort;
import com.bottrading.trading.application.port.out.ExchangePort.Estado;
import com.bottrading.trading.application.port.out.ExchangePort.Orden;
import com.sun.net.httpserver.HttpServer;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * Los mismos casos contra los dos exchanges: si uno se comporta distinto, cambiar de claves cambiaría lo que hace
 * la app. El servidor de mentira contesta con el formato que documenta cada uno.
 */
@DisplayName("Exchanges: Bitvavo y Bit2Me se comportan igual")
class ExchangeTest {

    private static final String BITVAVO = "bitvavo";
    private static final String CLAVE = "CLAVE-QUE-NO-SE-VE";
    private static final String SECRETO = "SECRETO-QUE-NO-SE-VE";
    private static final UUID ID = UUID.fromString("11111111-2222-3333-4444-555555555555");

    private record Peticion(String metodo, String ruta, String cuerpo) {
    }

    private final List<Peticion> peticiones = new CopyOnWriteArrayList<>();
    private final List<String> firmas = new CopyOnWriteArrayList<>();
    private final ListAppender<ILoggingEvent> log = new ListAppender<>();
    private final Logger registro = (Logger) LoggerFactory.getLogger(ExchangeRest.class);
    private HttpServer servidor;
    private boolean bitvavo;
    private boolean existe;
    private String estadoOrden;
    private int falloAlEnviar;
    private int falloAlConsultar;
    private boolean cuerpoIlegible;
    /** Campos de más en la orden que devuelve el servidor, con la coma delante. */
    private String campoHora;

    @BeforeEach
    void arrancar() throws IOException {
        existe = true;
        falloAlEnviar = 0;
        falloAlConsultar = 0;
        cuerpoIlegible = false;
        log.start();
        registro.addAppender(log);
        campoHora = "";
        servidor = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        servidor.createContext("/", intercambio -> {
            String cuerpo = new String(intercambio.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String ruta = intercambio.getRequestURI().toString();
            peticiones.add(new Peticion(intercambio.getRequestMethod(), ruta, cuerpo));
            String firma = intercambio.getRequestHeaders()
                    .getFirst(bitvavo ? "Bitvavo-Access-Signature" : "api-signature");
            if (firma != null) {
                firmas.add(firma);
            }
            boolean envio = "POST".equals(intercambio.getRequestMethod());
            int estado = envio && falloAlEnviar > 0 ? falloAlEnviar : 200;
            String respuesta = estado == 200 ? responder(ruta) : error();
            if (bitvavo && !existe && ruta.contains("/order?")) {
                estado = 404;
                respuesta = "{\"errorCode\":240,\"error\":\"No order found.\"}";
            }
            if (ruta.contains("ZZZ")) { // par que no existe
                estado = bitvavo ? 400 : 200;
                respuesta = bitvavo ? "{\"errorCode\":205,\"error\":\"market parameter is invalid.\"}" : "[]";
            }
            if (!envio && falloAlConsultar > 0 && ruta.contains("clientOrderId")) {
                estado = falloAlConsultar;
                respuesta = error();
            }
            if (envio && cuerpoIlegible) {
                respuesta = "<html>mantenimiento</html>";
            }
            byte[] bytes = respuesta.getBytes(StandardCharsets.UTF_8);
            intercambio.sendResponseHeaders(estado, bytes.length);
            intercambio.getResponseBody().write(bytes);
            intercambio.close();
        });
        servidor.start();
    }

    @AfterEach
    void parar() {
        servidor.stop(0);
        registro.detachAppender(log);
    }

    private String error() {
        return bitvavo ? "{\"errorCode\":216,\"error\":\"You do not have sufficient balance.\"}"
                : "{\"statusCode\":412,\"message\":\"Not enough funds\",\"errorPayload\":{\"code\":\"NOT_ENOUGH_BALANCE\"}}";
    }

    private String responder(String ruta) {
        if (bitvavo) {
            if (ruta.contains("/markets")) {
                return "{\"minOrderInBaseAsset\":\"0.0001\",\"minOrderInQuoteAsset\":\"5.00\",\"quantityDecimals\":8,"
                        + "\"tickSize\":\"0.10\"}";
            }
            if (ruta.contains("/ticker/price")) {
                return "{\"market\":\"BTC-EUR\",\"price\":\"45200\"}";
            }
            if (ruta.contains("/balance")) {
                return "[{\"symbol\":\"EUR\",\"available\":\"37.5\",\"inOrder\":\"12.5\"}]";
            }
            return "{\"orderId\":\"abc\",\"status\":\"" + estadoOrden + "\",\"filledAmount\":\"0.0002\","
                    + "\"filledAmountQuote\":\"9.02\",\"feePaid\":\"0.0225\",\"feeCurrency\":\"EUR\"" + campoHora + "}";
        }
        if (ruta.contains("/market-config")) {
            return "[{\"minAmount\":0.0001,\"minOrderSize\":5,\"amountPrecision\":8,\"tickSize\":0.1}]";
        }
        if (ruta.contains("/tickers")) {
            return "[{\"symbol\":\"BTC/EUR\",\"open\":45570.2,\"close\":45200,\"bid\":45199}]";
        }
        if (ruta.contains("/balance")) {
            return "[{\"currency\":\"EUR\",\"balance\":37.5,\"blockedBalance\":12.5}]";
        }
        String orden = "{\"id\":\"abc\",\"status\":\"" + estadoOrden + "\",\"filledAmount\":0.0002,\"cost\":9.02,"
                + "\"feeAmount\":0.0225,\"feeCurrency\":\"EUR\"" + campoHora + "}";
        if (ruta.contains("?clientOrderId=")) {
            return existe ? "[" + orden + "]" : "[]";
        }
        return orden;
    }

    private ExchangePort conectar(String nombre) {
        bitvavo = BITVAVO.equals(nombre);
        estadoOrden = "filled";
        String url = "http://127.0.0.1:" + servidor.getAddress().getPort();
        return bitvavo ? new BitvavoExchange(url, CLAVE, SECRETO) : new Bit2MeExchange(url, CLAVE, SECRETO);
    }

    private List<Peticion> envios() {
        return peticiones.stream().filter(p -> "POST".equals(p.metodo())).toList();
    }

    private static void igual(String esperado, BigDecimal real) {
        assertEquals(0, new BigDecimal(esperado).compareTo(real), () -> esperado + " != " + real);
    }

    @ParameterizedTest
    @ValueSource(strings = {BITVAVO, "bit2me"})
    @DisplayName("Saldo libre, compra, venta y búsqueda dan lo mismo en los dos")
    void operaciones(String nombre) {
        ExchangePort exchange = conectar(nombre);

        igual("37.5", exchange.saldos().get("EUR"));
        igual("45200", exchange.precio("BTC"));
        assertThrows(ExchangeException.class, () -> exchange.precio("ZZZ"), "sin precio falla, no vale cero");
        Orden compra = exchange.comprar("BTC", new BigDecimal("9.0299"), ID);
        assertEquals(Estado.EJECUTADA, compra.estado());
        igual("0.0002", compra.unidades());
        igual("9.02", compra.euros());
        igual("0.0225", compra.comision());
        assertTrue(envios().get(0).cuerpo().contains("\"9.02\""), "gasta euros, redondeados hacia abajo");
        assertTrue(envios().get(0).cuerpo().contains(ID.toString()), "lleva nuestro id");

        exchange.vender("BTC", new BigDecimal("0.000200009"), ID);
        assertTrue(envios().get(1).cuerpo().contains("\"0.00020000\""), "nunca vende más de lo que hay");

        assertEquals(compra, exchange.buscar("BTC", ID).orElseThrow());
        existe = false;
        assertTrue(exchange.buscar("BTC", ID).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {BITVAVO, "bit2me"})
    @DisplayName("El stop queda abierto en el exchange, con el precio ajustado al salto, y se puede cancelar")
    void stop(String nombre) {
        ExchangePort exchange = conectar(nombre);
        estadoOrden = bitvavo ? "awaitingTrigger" : "inactive";

        Orden stop = exchange.ponerStop("BTC", new BigDecimal("0.0002"), new BigDecimal("40000.17"), ID);

        assertEquals(Estado.ABIERTA, stop.estado());
        String cuerpo = envios().get(0).cuerpo();
        assertTrue(cuerpo.contains(bitvavo ? "\"triggerAmount\":\"40000.1\"" : "\"stopPrice\":\"40000.1\""), cuerpo);
        assertTrue(bitvavo || cuerpo.contains("\"price\":\"38000.0\""), cuerpo);

        exchange.cancelar("BTC", ID);
        Peticion borrado = peticiones.get(peticiones.size() - 1);
        assertEquals("DELETE", borrado.metodo());
        assertTrue(borrado.ruta().contains("abc"), borrado.ruta());
        estadoOrden = bitvavo ? "canceled" : "cancelled";
        assertEquals(Estado.CANCELADA, exchange.buscar("BTC", ID).orElseThrow().estado());
    }

    @ParameterizedTest
    @ValueSource(strings = {BITVAVO, "bit2me"})
    @DisplayName("Si se pierde la respuesta, busca la orden en vez de repetirla")
    void respuestaPerdida(String nombre) {
        ExchangePort exchange = conectar(nombre);
        BigDecimal euros = BigDecimal.TEN;
        falloAlEnviar = 503;

        assertEquals(Estado.EJECUTADA, exchange.comprar("BTC", euros, ID).estado());
        assertEquals(1, envios().size());

        existe = false;
        ExchangeException e = assertThrows(ExchangeException.class, () -> exchange.comprar("BTC", euros, ID));
        assertTrue(e.isIncierta(), "no se sabe si compró");
        assertEquals(2, envios().size());
    }

    @ParameterizedTest
    @ValueSource(strings = {BITVAVO, "bit2me"})
    @DisplayName("Un rechazo es definitivo, y por debajo del mínimo ni se envía")
    void rechazos(String nombre) {
        ExchangePort exchange = conectar(nombre);
        BigDecimal poco = new BigDecimal("4.99");
        BigDecimal migaja = new BigDecimal("0.00009");
        assertThrows(ExchangeException.class, () -> exchange.comprar("BTC", poco, ID));
        assertThrows(ExchangeException.class, () -> exchange.vender("BTC", migaja, ID));
        assertThrows(ExchangeException.class, () -> exchange.ponerStop("ZZZ", BigDecimal.TEN, BigDecimal.TEN, ID));
        assertEquals(0, envios().size());

        falloAlEnviar = bitvavo ? 400 : 412;
        ExchangeException e = assertThrows(ExchangeException.class, () -> exchange.comprar("BTC", BigDecimal.TEN, ID));
        assertFalse(e.isIncierta());
        assertTrue(e.getMessage().contains(bitvavo ? "216" : "NOT_ENOUGH_BALANCE"), e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {BITVAVO, "bit2me"})
    @DisplayName("La orden trae la hora de su última actualización; si falta o no se entiende, queda sin ella")
    void hora(String nombre) {
        ExchangePort exchange = conectar(nombre);
        assertNull(exchange.buscar("BTC", ID).orElseThrow().hora());

        campoHora = bitvavo ? ",\"updated\":1714986723402" : ",\"updatedAt\":\"2024-05-06T09:12:03.402Z\"";
        assertEquals(Instant.parse("2024-05-06T09:12:03.402Z"), exchange.buscar("BTC", ID).orElseThrow().hora());

        campoHora = bitvavo ? ",\"updated\":\"ayer\"" : ",\"updatedAt\":\"ayer\"";
        assertNull(exchange.buscar("BTC", ID).orElseThrow().hora());
    }

    private List<String> lineas() {
        return log.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }

    @ParameterizedTest
    @ValueSource(strings = {BITVAVO, "bit2me"})
    @DisplayName("Cada orden enviada queda en el log con la respuesta en bruto, sin claves ni firma")
    void logDeEnvios(String nombre) {
        ExchangePort exchange = conectar(nombre);

        exchange.comprar("BTC", BigDecimal.TEN, ID);

        Peticion envio = envios().get(0);
        String[] lineas = lineas().toArray(String[]::new);
        assertEquals(2, lineas.length, () -> String.join("\n", lineas));
        assertTrue(lineas[0].contains("POST " + envio.ruta() + " " + envio.cuerpo()), lineas[0]);
        assertTrue(lineas[1].contains("HTTP 200") && lineas[1].contains(responder(envio.ruta())), lineas[1]);
        assertTrue(log.list.stream().allMatch(e -> e.getLevel() == Level.INFO));

        exchange.cancelar("BTC", ID);
        assertTrue(lineas().get(2).contains("DELETE " + peticiones.get(peticiones.size() - 1).ruta()),
                () -> lineas().toString());
        assertTrue(lineas().get(3).contains("HTTP 200"), () -> lineas().toString());

        String todo = String.join("\n", lineas());
        assertFalse(firmas.isEmpty());
        assertFalse(todo.contains(CLAVE) || todo.contains(SECRETO), todo);
        assertTrue(firmas.stream().noneMatch(todo::contains), todo);
    }

    @ParameterizedTest
    @ValueSource(strings = {BITVAVO, "bit2me"})
    @DisplayName("Un rechazo queda en el log con el código y el mensaje del exchange")
    void logDeRechazos(String nombre) {
        ExchangePort exchange = conectar(nombre);
        falloAlEnviar = bitvavo ? 400 : 412;

        assertThrows(ExchangeException.class, () -> exchange.comprar("BTC", BigDecimal.TEN, ID));

        String respuesta = lineas().get(1);
        assertTrue(respuesta.contains("HTTP " + falloAlEnviar) && respuesta.contains(error()), respuesta);
    }

    @ParameterizedTest
    @ValueSource(strings = {BITVAVO, "bit2me"})
    @DisplayName("Una respuesta perdida a un envío queda en el log como tal")
    void logDeRespuestasPerdidas(String nombre) {
        ExchangePort exchange = conectar(nombre);
        existe = false;

        falloAlEnviar = 503;
        assertThrows(ExchangeException.class, () -> exchange.comprar("BTC", BigDecimal.TEN, ID));
        assertTrue(lineas().stream().anyMatch(l -> l.contains("HTTP 503")), () -> lineas().toString());

        falloAlEnviar = 0;
        cuerpoIlegible = true;
        assertThrows(ExchangeException.class, () -> exchange.comprar("BTC", BigDecimal.TEN, ID));
        assertTrue(lineas().stream().anyMatch(l -> l.contains("<html>mantenimiento</html>")),
                () -> lineas().toString());

        assertEquals(2, lineas().stream().filter(l -> l.contains("no se sabe si se hizo")).count(),
                () -> lineas().toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {BITVAVO, "bit2me"})
    @DisplayName("Consultar deja en el log la orden que ya no está abierta, y nada más")
    void logDeConsultas(String nombre) {
        ExchangePort exchange = conectar(nombre);

        exchange.saldos();
        exchange.precio("BTC");
        exchange.reglas("BTC");
        estadoOrden = bitvavo ? "awaitingTrigger" : "inactive";
        exchange.buscar("BTC", ID);
        assertTrue(lineas().isEmpty(), () -> lineas().toString());

        estadoOrden = "filled";
        exchange.buscar("BTC", ID);
        assertEquals(1, lineas().size(), () -> lineas().toString());
        assertTrue(lineas().get(0).contains("\"status\":\"filled\""), lineas().get(0));
    }

    @ParameterizedTest
    @ValueSource(strings = {BITVAVO, "bit2me"})
    @DisplayName("Con el límite de peticiones, la compra es un rechazo seguro y la búsqueda no da por no existente")
    void limiteDePeticiones(String nombre) {
        ExchangePort exchange = conectar(nombre);
        falloAlEnviar = 429;

        ExchangeException e = assertThrows(ExchangeException.class, () -> exchange.comprar("BTC", BigDecimal.TEN, ID));
        assertFalse(e.isIncierta(), "no compró");
        assertEquals(1, envios().size());

        falloAlConsultar = 429;
        assertThrows(ExchangeException.class, () -> exchange.buscar("BTC", ID));
    }

    @Test
    @DisplayName("Las firmas coinciden con los ejemplos que publica cada exchange")
    void firmas() {
        assertEquals("44d022723a20973a18f7ee97398b9fdd405d2d019c8d39e24b8cc0dcb39ca016",
                new BitvavoExchange("", "", "").firmar("k", "bitvavo", 1548172481125L, "POST", "/v2/order",
                        "{\"market\":\"BTC-EUR\",\"side\":\"buy\",\"price\":\"5000\",\"amount\":\"1.23\","
                                + "\"orderType\":\"limit\"}").get("Bitvavo-Access-Signature"));
        Bit2MeExchange bit2me = new Bit2MeExchange("", "", "");
        String secreto = "example_secret_do_not_use_in_production";
        assertEquals("IgazRn9MPHcJjAfhrVHzI46U9iIDb7qbXYcTIN+9vrktJ6M4rET7WH+wasF+/8Thp9tzjkWaFCL8ASSzlY4D8g==",
                bit2me.firmar("k", secreto, 1687155308L, "GET", "/v1/trading/wallet/balance", null)
                        .get("api-signature"));
        assertEquals("TnwJpXmBNukFWneZrjQk+SCRk9Ck13B2oK7kSpnKEpdQajo9l9pn5sUnwIQcsguFmFBHDGwS2aOjXlMnKSIyXQ==",
                bit2me.firmar("k", secreto, 1687155308L, "POST", "/v1/trading/order",
                        "{\"side\":\"buy\",\"symbol\":\"BTC/EUR\",\"price\":\"50000\",\"amount\":\"0.01\","
                                + "\"orderType\":\"limit\"}").get("api-signature"));
    }

    @Test
    @DisplayName("El fichero de claves decide el exchange, y tiene que ser privado")
    void fichero(@TempDir Path carpeta) throws IOException {
        Path fichero = carpeta.resolve("exchange.properties");
        ExchangeFactory fabrica = new ExchangeFactory(fichero);
        assertThrows(EnvironmentConfigException.class, fabrica::conectar);

        escribir(fichero, "exchange=Bitvavo\nkey=k\nsecret=s\n");
        assertInstanceOf(BitvavoExchange.class, fabrica.conectar());
        escribir(fichero, "exchange=bit2me\nkey=k\nsecret=s\n");
        assertInstanceOf(Bit2MeExchange.class, fabrica.conectar());
        escribir(fichero, "exchange=otro\nkey=k\nsecret=mi-secreto\n");
        String mensaje = assertThrows(EnvironmentConfigException.class, fabrica::conectar).getMessage();
        assertFalse(mensaje.contains("mi-secreto"));
        escribir(fichero, "exchange=bitvavo\nkey=k\nsecret=\n");
        assertThrows(EnvironmentConfigException.class, fabrica::conectar);

        escribir(fichero, "exchange=bitvavo\nkey=k\nsecret=s\n");
        Files.setPosixFilePermissions(fichero, PosixFilePermissions.fromString("rw-r--r--"));
        assertThrows(EnvironmentConfigException.class, fabrica::conectar);
    }

    private static void escribir(Path fichero, String texto) throws IOException {
        Files.writeString(fichero, texto);
        Files.setPosixFilePermissions(fichero, PosixFilePermissions.fromString("rw-------"));
    }
}
