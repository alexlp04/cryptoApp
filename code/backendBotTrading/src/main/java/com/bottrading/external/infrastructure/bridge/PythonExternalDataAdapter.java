package com.bottrading.external.infrastructure.bridge;

import java.io.IOException;
import java.io.InputStream;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.springframework.core.NestedExceptionUtils;
import org.springframework.stereotype.Component;

import com.bottrading.external.application.port.out.ExternalDataEnginePort;
import com.bottrading.shared.utils.PathConfig;
import com.bottrading.trading.infrastructure.bridge.PythonBridgeExecutionException;
import com.bottrading.trading.infrastructure.bridge.PythonBridgeFacade;
import com.bottrading.trading.infrastructure.bridge.PythonBridgeRequest;
import com.bottrading.trading.infrastructure.bridge.protocol.IpcMessagePackCodec;
import com.bottrading.trading.infrastructure.bridge.protocol.IpcMessageType;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/** Lanza {@code engine_external.py}: un solo intento de 10 minutos como mucho. */
@Slf4j
@Component
@RequiredArgsConstructor
public class PythonExternalDataAdapter implements ExternalDataEnginePort {

    private static final int TIMEOUT_MINUTES = 10;
    /** Desde cuándo se pide lo que no tiene ni una fila. */
    private static final LocalDate PRIMER_DIA = LocalDate.of(2017, 1, 1);

    private final PythonBridgeFacade pythonBridgeFacade;

    @Override
    public Descarga descargarSeries(Map<String, Map<String, LocalDate>> ultimas, LocalDate hasta) {
        Map<String, Map<String, String>> fechas = new HashMap<>();
        ultimas.forEach((nombre, monedas) -> monedas.forEach((moneda, fecha) ->
                fechas.computeIfAbsent(nombre, n -> new HashMap<>()).put(moneda, fecha.toString())));
        return pedir(Map.of("tipo", "series", "desde", PRIMER_DIA.toString(), "hasta", hasta.toString(),
                "ultimas", fechas));
    }

    @Override
    public Descarga descargarTitulares() {
        return pedir(Map.of("tipo", "titulares"));
    }

    private Descarga pedir(Map<String, Object> payload) {
        PythonBridgeRequest<Descarga> request = PythonBridgeRequest
                .<Descarga>builder(PathConfig.ENGINE_EXTERNAL_PATH)
                .operationName("external-data")
                .timeout(TIMEOUT_MINUTES, TimeUnit.MINUTES)
                .maxRetries(1)
                // Si el motor falla, sale con 1 y manda el motivo en la respuesta: se lee de ahí.
                .failOnNonZeroExit(false)
                .stdinWriter(os -> IpcMessagePackCodec.writeEnvelope(os, IpcMessageType.EXTERNAL_DATA_REQUEST, payload))
                .stdoutReader(this::leerDescarga)
                .onStderrLine(line -> log.info("PY [external]: {}", line))
                .build();
        try {
            return pythonBridgeFacade.execute(request);
        } catch (PythonBridgeExecutionException e) {
            throw new IllegalStateException(NestedExceptionUtils.getMostSpecificCause(e).getMessage(), e);
        }
    }

    @SuppressWarnings("unchecked")
    Descarga leerDescarga(InputStream inputStream) throws IOException {
        Map<String, Object> envelope = IpcMessagePackCodec.readEnvelope(inputStream);
        if (!(envelope.get("payload") instanceof Map<?, ?> payload) || !"success".equals(payload.get("status"))) {
            Object motivo = envelope.get("payload") instanceof Map<?, ?> error ? error.get("message") : null;
            throw new IllegalStateException(motivo == null ? "Respuesta del motor no válida" : motivo.toString());
        }
        List<Valor> valores = ((List<List<Object>>) payload.get("valores")).stream()
                .map(v -> new Valor((String) v.get(0), (String) v.get(1), LocalDate.parse((String) v.get(2)),
                        ((Number) v.get(3)).doubleValue()))
                .toList();
        List<Titular> titulares = ((List<List<Object>>) payload.get("titulares")).stream()
                .map(t -> new Titular((String) t.get(0), (String) t.get(1), ((Number) t.get(2)).longValue(),
                        (String) t.get(3), ((Number) t.get(4)).intValue()))
                .toList();
        return new Descarga(valores, titulares, (Map<String, String>) payload.get("errores"));
    }
}
