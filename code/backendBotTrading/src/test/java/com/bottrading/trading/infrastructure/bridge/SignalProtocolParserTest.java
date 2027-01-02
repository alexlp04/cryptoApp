package com.bottrading.trading.infrastructure.bridge;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.math.BigDecimal;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import com.bottrading.shared.exceptions.SignalProcessingException;

import lombok.extern.slf4j.Slf4j;

@Slf4j
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class SignalProtocolParserTest {

    @InjectMocks
    private SignalProtocolParser parser;

    // ─────────────────────────────────────────────────────────────────────────
    // HELPERS
    // ─────────────────────────────────────────────────────────────────────────
    private String buildSignalJson(String symbol, String action, double price) {
        return String.format(
                "{\"symbol\":\"%s\",\"action\":\"%s\",\"price\":%s,\"timeframe\":\"1h\",\"timestamp\":1234567890}",
                symbol, action, BigDecimal.valueOf(price).toPlainString());
    }

    // ─────────────────────────────────────────────────────────────────────────
    // CONSTRUCCIÓN
    // ─────────────────────────────────────────────────────────────────────────
    @Nested
    @DisplayName("CONSTRUCCIÓN: Instanciación del parser")
    class ConstructionTests {

        @Test
        @DisplayName("✓ La instancia no debe ser nula")
        void should_create_non_null_instance() {
            assertThat(parser, is(notNullValue()));
        }

        @Test
        @DisplayName("✓ Debe aceptar instanciación directa sin dependencias")
        void should_instantiate_directly() {
            SignalProtocolParser p = new SignalProtocolParser();
            assertThat(p, is(notNullValue()));
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // parseLineaLog() — líneas de log normales
    // ─────────────────────────────────────────────────────────────────────────
    @Nested
    @DisplayName("parseLineaLog() — Líneas sin prefijo SIGNAL")
    class ParseLogLineTests {

        @Test
        @DisplayName("✓ Debe retornar null para línea de log normal sin prefijo SIGNAL")
        void should_return_null_for_plain_log_line() {
            SignalDTO result = parser.parseLineaLog("INFO: RSI calculado = 55.3", 1L);
            assertThat(result, is(nullValue()));
        }

        @Test
        @DisplayName("✓ Debe retornar null para línea vacía")
        void should_return_null_for_empty_line() {
            SignalDTO result = parser.parseLineaLog("", 1L);
            assertThat(result, is(nullValue()));
        }

        @Test
        @DisplayName("✓ Debe retornar null para línea de error Python")
        void should_return_null_for_python_error_line() {
            SignalDTO result = parser.parseLineaLog("ERROR: Traceback (most recent call last)", 2L);
            assertThat(result, is(nullValue()));
        }

        @Test
        @DisplayName("✓ Debe ser tolerante a líneas con solo espacios")
        void should_return_null_for_whitespace_only() {
            SignalDTO result = parser.parseLineaLog("   ", 1L);
            assertThat(result, is(nullValue()));
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // parseLineaLog() — líneas con prefijo SIGNAL
    // ─────────────────────────────────────────────────────────────────────────
    @Nested
    @DisplayName("parseLineaLog() — Líneas con prefijo SIGNAL")
    class ParseSignalLineTests {

        @Test
        @DisplayName("✓ Debe parsear señal BUY válida con todos los campos")
        void should_parse_valid_buy_signal() {
            String line = "SIGNAL\t" + buildSignalJson("BTCUSDT", "BUY", 42000.0);

            SignalDTO result = parser.parseLineaLog(line, 1L);

            assertThat(result, is(notNullValue()));
            assertThat(result.getSymbol(), is("BTCUSDT"));
            assertThat(result.getAction(), is("BUY"));
            assertThat(result.getPrice().compareTo(new BigDecimal("42000.0")), is(0));
        }

        @Test
        @DisplayName("✓ Debe parsear señal SELL válida")
        void should_parse_valid_sell_signal() {
            String line = "SIGNAL\t" + buildSignalJson("ETHUSDT", "SELL", 3000.5);

            SignalDTO result = parser.parseLineaLog(line, 2L);

            assertThat(result, is(notNullValue()));
            assertThat(result.getSymbol(), is("ETHUSDT"));
            assertThat(result.getAction(), is("SELL"));
        }

        @Test
        @DisplayName("✓ Debe parsear las señales de corto SHORT y COVER")
        void should_parse_short_and_cover_signals() {
            assertThat(parser.parseLineaLog("SIGNAL\t" + buildSignalJson("BTCUSDT", "SHORT", 42000.0), 1L)
                    .getAction(), is("SHORT"));
            assertThat(parser.parseLineaLog("SIGNAL\t" + buildSignalJson("BTCUSDT", "cover", 41000.0), 1L)
                    .getAction(), is("COVER"));
        }

        @Test
        @DisplayName("✓ Debe funcionar con espacios alrededor de la línea (trim)")
        void should_handle_leading_trailing_spaces() {
            String line = "  SIGNAL\t" + buildSignalJson("BTCUSDT", "BUY", 40000.0) + "  ";

            SignalDTO result = parser.parseLineaLog(line, 1L);

            assertThat(result, is(notNullValue()));
            assertThat(result.getAction(), is("BUY"));
        }

        @Test
        @DisplayName("✓ Debe retornar null para JSON malformado tras prefijo SIGNAL")
        void should_return_null_for_malformed_json() {
            String line = "SIGNAL\t{ invalid json !!!";

            SignalDTO result = parser.parseLineaLog(line, 1L);

            assertThat(result, is(nullValue()));
        }

        @Test
        @DisplayName("✓ Debe retornar null para JSON vacío tras prefijo SIGNAL")
        void should_return_null_for_empty_json() {
            String line = "SIGNAL\t";

            SignalDTO result = parser.parseLineaLog(line, 1L);

            assertThat(result, is(nullValue()));
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // parseLineaLog() / isHeartbeat() — líneas de heartbeat (liveness)
    // ─────────────────────────────────────────────────────────────────────────
    @Nested
    @DisplayName("Heartbeat — líneas de liveness")
    class HeartbeatTests {

        @Test
        @DisplayName("✓ Debe reconocer una línea HEARTBEAT con payload JSON")
        void should_detect_heartbeat_with_payload() {
            assertThat(parser.isHeartbeat("HEARTBEAT\t{\"type\":\"heartbeat\"}"), is(true));
        }

        @Test
        @DisplayName("✓ Debe reconocer HEARTBEAT con espacios alrededor")
        void should_detect_heartbeat_with_spaces() {
            assertThat(parser.isHeartbeat("  HEARTBEAT\t{}  "), is(true));
        }

        @Test
        @DisplayName("✓ Un heartbeat no debe producir señal (retorna null)")
        void should_return_null_for_heartbeat() {
            SignalDTO result = parser.parseLineaLog("HEARTBEAT\t{\"type\":\"heartbeat\"}", 1L);
            assertThat(result, is(nullValue()));
        }

        @Test
        @DisplayName("✓ Una línea de log normal no debe considerarse heartbeat")
        void should_not_detect_plain_log_as_heartbeat() {
            assertThat(parser.isHeartbeat("INFO: conectando a Binance"), is(false));
        }

        @Test
        @DisplayName("✓ isHeartbeat debe ser tolerante a null")
        void should_handle_null_in_is_heartbeat() {
            assertThat(parser.isHeartbeat(null), is(false));
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // validarSignal (via parseLineaLog) — campo symbol
    // ─────────────────────────────────────────────────────────────────────────
    @Nested
    @DisplayName("VALIDAR SEÑAL: una línea inválida se descarta sin matar el motor (#70)")
    class ValidarSignalTests {

        private String line(String json) {
            return "SIGNAL\t" + json;
        }

        @Test
        @DisplayName("✓ Falta el symbol → descartada (null)")
        void should_discard_when_symbol_is_missing() {
            assertThat(parser.parseLineaLog(
                    line("{\"action\":\"BUY\",\"price\":40000,\"timestamp\":1234}"), 1L), is(nullValue()));
        }

        @Test
        @DisplayName("✓ symbol vacío → descartada")
        void should_discard_when_symbol_is_empty() {
            assertThat(parser.parseLineaLog(line(
                    "{\"symbol\":\"\",\"action\":\"BUY\",\"price\":40000,\"timestamp\":1234}"), 1L), is(nullValue()));
        }

        @Test
        @DisplayName("✓ Falta o está vacía la action → descartada")
        void should_discard_when_action_is_missing_or_empty() {
            assertThat(parser.parseLineaLog(line(
                    "{\"symbol\":\"BTCUSDT\",\"price\":40000,\"timestamp\":1234}"), 1L), is(nullValue()));
            assertThat(parser.parseLineaLog(line(
                    "{\"symbol\":\"BTCUSDT\",\"action\":\"\",\"price\":40000,\"timestamp\":1234}"), 1L),
                    is(nullValue()));
        }

        @Test
        @DisplayName("✓ Acción desconocida → descartada")
        void should_discard_unknown_action() {
            assertThat(parser.parseLineaLog(line(
                    "{\"symbol\":\"BTCUSDT\",\"action\":\"HOLD\",\"price\":40000,\"timestamp\":1234}"), 1L),
                    is(nullValue()));
        }

        @Test
        @DisplayName("✓ Precio ausente, 0 o negativo → descartada (posición imposible de cerrar)")
        void should_discard_when_price_is_not_positive() {
            for (String price : new String[] {"", ",\"price\":0", ",\"price\":-5"}) {
                assertThat(parser.parseLineaLog(line(
                        "{\"symbol\":\"BTCUSDT\",\"action\":\"BUY\",\"timestamp\":1234" + price + "}"), 1L),
                        is(nullValue()));
            }
        }

        @Test
        @DisplayName("✓ Timestamp ausente → descartada")
        void should_discard_when_timestamp_is_missing() {
            assertThat(parser.parseLineaLog(line(
                    "{\"symbol\":\"BTCUSDT\",\"action\":\"BUY\",\"price\":40000}"), 1L), is(nullValue()));
        }

        @Test
        @DisplayName("✓ La acción en minúsculas se normaliza a mayúsculas")
        void should_normalize_action_to_upper_case() {
            SignalDTO result = parser.parseLineaLog(line(
                    "{\"symbol\":\"BTCUSDT\",\"action\":\"buy\",\"price\":40000,\"timestamp\":1234}"), 1L);

            assertThat(result, is(notNullValue()));
            assertThat(result.getAction(), is("BUY"));
        }
    }

    @Test
    @DisplayName("✓ Señal real del motor Python (is_real, source) se parsea y conserva el flag (#53 #54)")
    void should_parse_signal_emitted_by_python_engine() {
        String json = "{\"symbol\":\"BTCUSDT\",\"action\":\"BUY\",\"timeframe\":\"1h\","
                + "\"price\":\"67123.45\",\"timestamp\":1234567890,\"is_real\":true,\"source\":\"AI_XGB\"}";

        SignalDTO signal = parser.parseLineaLog("SIGNAL\t" + json, 1L);

        assertThat(signal, is(notNullValue()));
        assertThat(signal.isReal(), is(true));
        assertThat(signal.getPrice(), is(new BigDecimal("67123.45")));
    }

    @Test
    @DisplayName("El BUY real de engine_rt (strings) y el de engine_ai_rt (números) traen stop y objetivo (#99)")
    void should_parse_stop_and_target_from_both_python_engines() {
        SignalDTO rt = parser.parseLineaLog("SIGNAL\t{\"symbol\":\"BTCUSDT\",\"action\":\"BUY\","
                + "\"timeframe\":\"1h\",\"price\":\"100.5\",\"timestamp\":1,\"is_real\":false,"
                + "\"reason\":\"SIGNAL\",\"stop_loss\":\"95.25\",\"take_profit\":\"110.5\"}", 1L);
        SignalDTO ai = parser.parseLineaLog("SIGNAL\t{\"symbol\":\"BTCUSDT\",\"action\":\"BUY\","
                + "\"timeframe\":\"1h\",\"price\":100.5,\"timestamp\":1,\"is_real\":false,"
                + "\"source\":\"AI_XGB\",\"stop_loss\":95.25,\"take_profit\":110.5}", 1L);

        for (SignalDTO dto : new SignalDTO[] {rt, ai}) {
            assertThat(dto.getStopLoss().compareTo(new BigDecimal("95.25")), is(0));
            assertThat(dto.getTakeProfit().compareTo(new BigDecimal("110.5")), is(0));
        }
        assertThat(rt.getReason(), is("SIGNAL"));
    }

    @Test
    @DisplayName("Un stop que saltó sin nadie mirando dice cuándo; las demás señales no (#181)")
    void should_read_occurred_at_only_when_present() {
        String base = "SIGNAL\t{\"symbol\":\"BTCUSDT\",\"action\":\"SELL\",\"price\":1,\"timestamp\":1";

        assertEquals(1_800_000_000_000L,
                parser.parseLineaLog(base + ",\"occurred_at\":1800000000000}", 1L).getOccurredAt());
        assertNull(parser.parseLineaLog(base + "}", 1L).getOccurredAt());
    }

    @Test
    @DisplayName("El latido dice hasta cuándo se ha vigilado cada moneda (#181)")
    void should_read_watched_until_from_heartbeat() {
        assertEquals(Map.of("BTCUSDT", 1_800_000_000_000L), parser.vigiladaHasta(
                "HEARTBEAT\t{\"type\": \"heartbeat\", \"watched_until\": {\"BTCUSDT\": 1800000000000}}"));
    }

    @Test
    @DisplayName("Sin watched_until, con JSON roto o en otra línea no hay nada que anotar (#181)")
    void should_ignore_heartbeat_without_watched_until() {
        assertEquals(Map.of(), parser.vigiladaHasta("HEARTBEAT\t{\"type\": \"heartbeat\"}"));
        assertEquals(Map.of(), parser.vigiladaHasta("HEARTBEAT\t{\"watched_until\": {\"BTC"));
        assertEquals(Map.of(), parser.vigiladaHasta("HEARTBEAT\t{\"watched_until\": {\"BTCUSDT\": null}}"));
        assertEquals(Map.of(), parser.vigiladaHasta("HEARTBEAT"));
        assertEquals(Map.of(), parser.vigiladaHasta("un log cualquiera"));
    }

    @Test
    @DisplayName("El latido dice las series que faltan; sin la clave, ninguna; lo demás no dice nada (#192)")
    void sin_externos_del_latido() {
        SignalProtocolParser parser = new SignalProtocolParser();

        org.junit.jupiter.api.Assertions.assertEquals(java.util.Optional.of(java.util.List.of("funding", "vix")),
                parser.sinExternos("HEARTBEAT\t{\"sin_externos\": [\"funding\", \"vix\"]}"));
        org.junit.jupiter.api.Assertions.assertEquals(java.util.Optional.of(java.util.List.of()),
                parser.sinExternos("HEARTBEAT\t{\"type\": \"heartbeat\"}"));
        for (String linea : new String[] {"HEARTBEAT", "HEARTBEAT\t{roto", "un log", "SIGNAL\t{}"}) {
            org.junit.jupiter.api.Assertions.assertEquals(java.util.Optional.empty(), parser.sinExternos(linea), linea);
        }
    }
}
