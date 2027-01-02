package com.bottrading.external.infrastructure.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.LocalDate;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.bottrading.external.application.port.out.ExternalDataEnginePort.Descarga;
import com.bottrading.external.application.port.out.ExternalDataEnginePort.Titular;
import com.bottrading.external.application.port.out.ExternalDataEnginePort.Valor;
import com.bottrading.trading.infrastructure.bridge.PythonBridgeExecutionException;
import com.bottrading.trading.infrastructure.bridge.PythonBridgeFacade;
import com.bottrading.trading.infrastructure.bridge.PythonBridgeRequest;
import com.bottrading.trading.infrastructure.bridge.protocol.IpcMessagePackCodec;
import com.bottrading.trading.infrastructure.bridge.protocol.IpcMessageType;

class PythonExternalDataAdapterTest {

    private final PythonBridgeFacade puente = mock(PythonBridgeFacade.class);
    private final PythonExternalDataAdapter adaptador = new PythonExternalDataAdapter(puente);

    private static ByteArrayInputStream respuesta(Map<String, Object> payload) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        IpcMessagePackCodec.writeEnvelope(out, IpcMessageType.EXTERNAL_DATA_RESPONSE, payload);
        return new ByteArrayInputStream(out.toByteArray());
    }

    @Test
    @DisplayName("Pide las series desde 2017 con lo último de cada una, con 10 minutos como mucho y un solo intento (#183)")
    void peticion() throws Exception {
        adaptador.descargarSeries(Map.of("funding", Map.of("BTC", LocalDate.of(2026, 12, 28)),
                "vix", Map.of("", LocalDate.of(2026, 12, 24))), LocalDate.of(2026, 12, 29));

        ArgumentCaptor<PythonBridgeRequest<?>> captor = ArgumentCaptor.forClass(PythonBridgeRequest.class);
        verify(puente).execute(captor.capture());
        PythonBridgeRequest<?> peticion = captor.getValue();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        peticion.stdinWriter().accept(out);
        Map<String, Object> envelope = IpcMessagePackCodec.readEnvelope(new ByteArrayInputStream(out.toByteArray()));

        assertEquals("EXTERNAL_DATA_REQUEST", envelope.get("message_type"));
        assertEquals(Map.of("tipo", "series", "desde", "2017-01-01", "hasta", "2026-12-29", "ultimas",
                Map.of("funding", Map.of("BTC", "2026-12-28"), "vix", Map.of("", "2026-12-24"))),
                envelope.get("payload"));
        assertEquals(10, peticion.timeout());
        assertEquals(TimeUnit.MINUTES, peticion.timeoutUnit());
        assertEquals(1, peticion.maxRetries());
    }

    @Test
    @DisplayName("Lee valores, titulares y los errores de las fuentes que fallaron (#183)")
    void respuesta_con_errores() throws Exception {
        Descarga descarga = adaptador.leerDescarga(respuesta(Map.of("status", "success",
                "valores", List.of(List.of("funding", "BTC", "2026-12-28", 0.0001)),
                "titulares", List.of(List.of("biz", "7", 1_800_000_000_000L, "hola 🚀", 4)),
                "errores", Map.of("fred", "HTTP 500"))));

        assertEquals(List.of(new Valor("funding", "BTC", LocalDate.of(2026, 12, 28), 0.0001)), descarga.valores());
        assertEquals(List.of(new Titular("biz", "7", 1_800_000_000_000L, "hola 🚀", 4)), descarga.titulares());
        assertEquals(Map.of("fred", "HTTP 500"), descarga.errores());
    }

    @Test
    @DisplayName("Una primera descarga de 100 000 valores, varios MB, se lee entera (#183)")
    void respuesta_grande() throws Exception {
        List<Object> fila = List.of("direcciones_activas", "", "2026-12-28", 123456.789);

        Descarga descarga = adaptador.leerDescarga(respuesta(Map.of("status", "success",
                "valores", Collections.nCopies(100_000, fila), "titulares", List.of(), "errores", Map.of())));

        assertEquals(100_000, descarga.valores().size());
    }

    @Test
    @DisplayName("Un error del motor o del puente sale con su motivo (#183)")
    void errores() throws Exception {
        ByteArrayInputStream error = respuesta(Map.of("status", "error", "message", "Tipo no válido"));
        assertEquals("Tipo no válido",
                assertThrows(IllegalStateException.class, () -> adaptador.leerDescarga(error)).getMessage());

        when(puente.execute(any())).thenThrow(
                new PythonBridgeExecutionException("falló", new IOException("sin python")));
        assertEquals("sin python",
                assertThrows(IllegalStateException.class, adaptador::descargarTitulares).getMessage());
    }
}
