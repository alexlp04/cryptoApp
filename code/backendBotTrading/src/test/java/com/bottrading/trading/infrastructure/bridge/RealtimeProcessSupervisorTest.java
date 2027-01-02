package com.bottrading.trading.infrastructure.bridge;

import com.bottrading.external.application.TablaExterna;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.bottrading.strategy.domain.InstanciaEstrategia;
import com.bottrading.trading.infrastructure.bridge.protocol.IpcMessagePackCodec;

class RealtimeProcessSupervisorTest {

    private final RealtimeProcessSupervisor supervisor =
            new RealtimeProcessSupervisor(mock(PythonBridgeFacade.class));

    private static final Map<String, Object> ESPERADO = Map.of("nombre", List.of("funding"), "moneda",
            List.of("BTC"), "fecha", List.of("2024-01-31"), "valor", List.of(0.0003), "visto_en",
            List.of(1_800_000_000_000L));

    private static TablaExterna tabla() {
        return new TablaExterna(List.of("funding"), List.of("BTC"), List.of("2024-01-31"), List.of(0.0003),
                List.of(1_800_000_000_000L));
    }

    private InstanciaEstrategia instancia(boolean real, BigDecimal risk) {
        return InstanciaEstrategia.inicializar(null, null, "1h", List.of("BTCUSDT"), real, 1L,
                risk, new BigDecimal("1000"));
    }

    @Test
    @DisplayName("El payload RT lleva is_real y risk_per_trade de la instancia (#85 #92)")
    void should_send_is_real_and_risk_per_trade() {
        Map<String, Object> payload =
                supervisor.construirPayload(instancia(true, new BigDecimal("0.05")), List.of("BTCUSDT"), java.util.Map.of(), java.util.Map.of());

        assertEquals(true, payload.get("is_real"));
        assertEquals(new BigDecimal("0.05"), payload.get("risk_per_trade"));
    }

    @Test
    @DisplayName("Sin riesgo definido se omite risk_per_trade y Python usa su valor por defecto")
    void should_omit_risk_when_null() {
        Map<String, Object> payload =
                supervisor.construirPayload(instancia(false, null), List.of("BTCUSDT"), java.util.Map.of(), java.util.Map.of());

        assertEquals(false, payload.get("is_real"));
        assertFalse(payload.containsKey("risk_per_trade"));
        assertTrue(payload.containsKey("capital"));
    }

    @Test
    @DisplayName("El payload RT ya no lleva modo de señal")
    void should_not_send_signal_mode() {
        Map<String, Object> payload = supervisor.construirPayload(instancia(false, null), List.of("BTCUSDT"),
                Map.of(), Map.of());

        assertFalse(payload.containsKey("signal_mode"));
    }

    @Test
    @DisplayName("Las posiciones abiertas viajan al motor para que siga vigilando su stop y su objetivo")
    void open_positions_are_sent_to_the_engine() {
        java.util.Map<String, java.util.Map<String, Object>> abiertas =
                java.util.Map.of("BTCUSDT", java.util.Map.of("stop", 95.0, "take_profit", 110.0));

        Map<String, Object> payload = supervisor.construirPayload(
                instancia(false, new BigDecimal("0.05")), List.of("BTCUSDT"), abiertas, java.util.Map.of());

        assertEquals(abiertas, payload.get("open_positions"));
    }

    @Test
    @DisplayName("El payload lleva hasta cuándo se vigiló cada moneda, para revisar lo perdido (#181)")
    void watched_until_is_sent_to_the_engine() {
        Map<String, Object> payload = supervisor.construirPayload(instancia(false, null), List.of("BTCUSDT"),
                Map.of(), Map.of("BTCUSDT", 1_800_000_000_000L));

        assertEquals(Map.of("BTCUSDT", 1_800_000_000_000L), payload.get("watched_until"));
    }

    /** El stdin del proceso: recuerda si lo han cerrado. */
    private static final class Entrada extends ByteArrayOutputStream {
        private boolean cerrada;

        @Override
        public void close() {
            cerrada = true;
        }
    }

    @Test
    @DisplayName("El stdin queda abierto tras la configuración y por él van los avisos (#187)")
    void stdin_stays_open_for_position_messages() throws Exception {
        Entrada stdin = new Entrada();
        Process proceso = mock(Process.class);
        when(proceso.getOutputStream()).thenReturn(stdin);
        Map<String, Object> posicion = Map.of("stop", 95.0, "take_profit", 110.0, "side", "LONG");

        supervisor.enviarPayload(proceso, instancia(false, null), List.of("BTCUSDT"), Map.of(), Map.of(),
                Map.of("BTCUSDT", 1_800_000_000_000L), tabla());
        supervisor.enviarPosicion(proceso, "BTCUSDT", posicion, 1_800_000_000_000L);
        supervisor.enviarPosicion(proceso, "ETHUSDT", null, null);
        supervisor.enviarDatosExternos(proceso, tabla());

        assertFalse(stdin.cerrada);
        InputStream enviado = new ByteArrayInputStream(stdin.toByteArray());
        Map<String, Object> configuracion = IpcMessagePackCodec.readEnvelope(enviado);
        assertEquals("RT_SIGNAL", configuracion.get("message_type"));
        assertEquals(Map.of("BTCUSDT", 1_800_000_000_000L),
                ((Map<?, ?>) configuracion.get("payload")).get("last_stops"));

        Map<String, Object> aviso = IpcMessagePackCodec.readEnvelope(enviado);
        assertEquals("RT_POSITION", aviso.get("message_type"));
        assertEquals(Map.of("symbol", "BTCUSDT", "position", posicion, "stopped_at", 1_800_000_000_000L),
                aviso.get("payload"));

        Map<String, Object> vacio = new HashMap<>();
        vacio.put("symbol", "ETHUSDT");
        vacio.put("position", null);
        vacio.put("stopped_at", null);
        assertEquals(vacio, IpcMessagePackCodec.readEnvelope(enviado).get("payload"));

        Map<String, Object> externos = IpcMessagePackCodec.readEnvelope(enviado);
        assertEquals("RT_EXTERNAL", externos.get("message_type"));
        assertEquals(Map.of("external_data", ESPERADO), externos.get("payload"));
        assertEquals(ESPERADO, ((Map<?, ?>) configuracion.get("payload")).get("external_data"));
    }
}
