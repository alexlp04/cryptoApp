package com.bottrading.training.infrastructure.bridge;

import static org.mockito.Mockito.when;
import com.bottrading.external.application.TablaExterna;
import com.bottrading.external.application.port.in.LeerDatosExternosUseCase;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.mock;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.bottrading.market.domain.Vela;
import com.bottrading.trading.infrastructure.bridge.PythonBridgeFacade;
import com.bottrading.trading.infrastructure.bridge.protocol.IpcMessagePackCodec;
import com.bottrading.trading.infrastructure.bridge.protocol.IpcMessageType;
import com.bottrading.training.domain.OptimizationResult;
import com.bottrading.training.domain.TrainingResult;

class PythonAdaptersErrorTest {

    private static ByteArrayInputStream respuesta(IpcMessageType type, Map<String, Object> payload) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        IpcMessagePackCodec.writeEnvelope(out, type, payload);
        return new ByteArrayInputStream(out.toByteArray());
    }

    private static LeerDatosExternosUseCase datos() {
        LeerDatosExternosUseCase datos = mock(LeerDatosExternosUseCase.class);
        when(datos.leer(any(), any())).thenReturn(new TablaExterna(List.of(), List.of(), List.of(), List.of(),
                List.of()));
        return datos;
    }

    @Test
    @DisplayName("El mensaje de error de Python (clave 'message') llega al resultado de entrenamiento (#66)")
    void training_error_message_reaches_the_result() throws IOException {
        PythonTrainingAdapter adapter = new PythonTrainingAdapter(mock(PythonBridgeFacade.class), datos());

        TrainingResult result = adapter.leerTrainingResult(
                respuesta(IpcMessageType.TRAIN_RESPONSE, Map.of("status", "error", "message", "dataset vacío")));

        assertFalse(result.success());
        assertEquals("dataset vacío", result.errorMessage());
    }

    @Test
    @DisplayName("El mensaje de error de Python llega al resultado de optimización (#66)")
    void optimization_error_message_reaches_the_result() throws IOException {
        PythonOptimizationAdapter adapter = new PythonOptimizationAdapter(mock(PythonBridgeFacade.class), datos());

        OptimizationResult result = adapter.leerOptimizationResult(
                respuesta(IpcMessageType.OPTIMIZE_RESPONSE, Map.of("status", "error", "message", "ningún trial")));

        assertFalse(result.success());
        assertEquals("ningún trial", result.errorMessage());
    }

    /** Fachada de verdad con un proceso de verdad: un guion de sh hace de motor. */
    private static PythonBridgeFacade motor(String guion) throws Exception {
        PythonBridgeFacade facade = spy(new PythonBridgeFacade());
        doAnswer(i -> new ProcessBuilder("sh", "-c", guion).start())
                .when(facade).startProcess(any(), any(), anyBoolean(), any());
        return facade;
    }

    private static List<String> erroresDeAmbos(PythonBridgeFacade facade) {
        Map<String, List<Vela>> velas = Map.of("BTCUSDT", List.of());
        TrainingResult training = new PythonTrainingAdapter(facade, datos())
                .ejecutarEntrenamiento("svm", Map.of(), null, velas, "1h", 0);
        OptimizationResult optimization = new PythonOptimizationAdapter(facade, datos())
                .ejecutarOptimizacion("svm", null, velas, "1h", 0.5, 0, 1, 2);
        assertFalse(training.success());
        assertFalse(optimization.success());
        return List.of(training.errorMessage(), optimization.errorMessage());
    }

    @Test
    @DisplayName("El motor explica el fallo y sale con 1: su texto llega al resultado")
    void the_engine_message_survives_a_non_zero_exit(@TempDir Path tmp) throws Exception {
        Path frame = tmp.resolve("respuesta");
        Files.write(frame, respuesta(IpcMessageType.ERROR,
                Map.of("status", "error", "message", "No hay suficientes datos limpios")).readAllBytes());

        List<String> errores = erroresDeAmbos(motor("cat >/dev/null; cat '" + frame + "'; exit 1"));

        assertEquals(List.of("No hay suficientes datos limpios", "No hay suficientes datos limpios"), errores);
    }

    @Test
    @DisplayName("El motor muere sin responder: se dice con qué código, sin volcar stderr")
    void a_silent_death_reports_the_exit_code() throws Exception {
        List<String> errores = erroresDeAmbos(motor("cat >/dev/null; echo 'Traceback /ruta/secreta' >&2; exit 137"));

        String esperado = "El motor de Python terminó con código 137 sin dar respuesta: mira los logs";
        assertEquals(List.of(esperado, esperado), errores);
    }

    @Test
    @DisplayName("Si muere antes de leer la petición también se dice el código, no un «Broken pipe»")
    void a_death_before_reading_stdin_reports_the_exit_code() throws Exception {
        List<Vela> muchas = java.util.stream.IntStream.range(0, 5000).mapToObj(i -> {
            Vela v = new Vela();
            v.setSymbol("BTCUSDT");
            v.setOpenTime((long) i);
            v.setOpen(java.math.BigDecimal.ONE);
            v.setHigh(java.math.BigDecimal.ONE);
            v.setLow(java.math.BigDecimal.ONE);
            v.setClose(java.math.BigDecimal.ONE);
            v.setVolume(java.math.BigDecimal.ONE);
            return v;
        }).toList();

        TrainingResult result = new PythonTrainingAdapter(motor("exit 1"), datos())
                .ejecutarEntrenamiento("svm", Map.of(), null, Map.of("BTCUSDT", muchas), "1h", 0);

        assertEquals("El motor de Python terminó con código 1 sin dar respuesta: mira los logs", result.errorMessage());
    }
}
