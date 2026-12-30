package com.bottrading.backtesting.application;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import com.bottrading.backtesting.application.port.in.ExecuteBacktestUseCase;
import com.bottrading.backtesting.application.port.out.BacktestPersistencePort;
import com.bottrading.backtesting.infrastructure.StatsCsvRepository;
import com.bottrading.market.application.port.out.VelaRepositoryPort;
import com.bottrading.market.application.port.out.VelaRepositoryPort.ColumnasDeVelas;
import com.bottrading.shared.exceptions.DataFetchException;
import com.bottrading.shared.exceptions.StrategyExecutionException;
import com.bottrading.shared.utils.ConsoleLoader;
import com.bottrading.shared.utils.PathConfig;
import com.bottrading.trading.infrastructure.bridge.PythonBridgeExecutionException;
import com.bottrading.trading.infrastructure.bridge.PythonBridgeFacade;
import com.bottrading.trading.infrastructure.bridge.PythonBridgeRequest;
import com.bottrading.trading.infrastructure.bridge.protocol.IpcMessagePackCodec;
import com.bottrading.trading.infrastructure.bridge.protocol.IpcMessageType;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
public class BacktestingService implements ExecuteBacktestUseCase {

    private final Gson gson = new Gson();
    private final VelaRepositoryPort velaRepository;
    private final BacktestPersistencePort backtestPersistencePort;
    private final StatsCsvRepository statsCsvRepository;
    private final PythonBridgeFacade pythonBridgeFacade;

    public BacktestingService(VelaRepositoryPort velaRepository,
            BacktestPersistencePort backtestPersistencePort,
            StatsCsvRepository statsCsvRepository,
            PythonBridgeFacade pythonBridgeFacade) {
        this.velaRepository = velaRepository;
        this.backtestPersistencePort = backtestPersistencePort;
        this.statsCsvRepository = statsCsvRepository;
        this.pythonBridgeFacade = pythonBridgeFacade;
    }

    @Override
    @SuppressWarnings("java:S107")
    public String ejecutarBacktest(String nombreEstra, String modelName, String tf, List<String> coins,
            BigDecimal capitalAsignado, BigDecimal risk, boolean limpiarBacktestsPrevios,
            boolean guardarTrades) {

        // Primero todo lo que puede fallar sin efectos: nombre de estrategia y datos.
        // Solo después se borran los resultados previos (si no, un typo o la falta de datos los perdía).
        String strategyPath = PathConfig.getValidStrategyPath(nombreEstra);

        Map<String, ColumnasDeVelas> velasPorSimbolo;
        ConsoleLoader.getInstance().startDots("Cargando datos históricos del portfolio...");
        try {
            velasPorSimbolo = cargarDatosHistoricos(coins, tf);
        } finally {
            ConsoleLoader.getInstance().stopClear();
        }

        if (velasPorSimbolo.isEmpty()) {
            throw new DataFetchException("No hay datos históricos para " + coins + " en " + tf
                    + ". Ejecuta 'fetch' antes del backtest.");
        }

        if (limpiarBacktestsPrevios) {
            backtestPersistencePort.limpiarResultadosPrevios(nombreEstra);
        }

        String jsonResultado = ejecutarMotorBacktest(strategyPath, nombreEstra, modelName, tf, velasPorSimbolo,
                capitalAsignado, risk, guardarTrades);

        if (jsonResultado != null && !jsonResultado.isEmpty()) {
            jsonResultado = revisarResultado(jsonResultado, coins, velasPorSimbolo.keySet());
            statsCsvRepository.guardarEstadisticasDelBacktest(nombreEstra, tf, modelName, jsonResultado);
            ConsoleLoader.getInstance().stopClear();
            log.info("Resultados guardados en: {}{}{}", PathConfig.RESULTS_DIR, File.separator, nombreEstra);
            return jsonResultado;
        } else {
            throw new StrategyExecutionException("El motor de backtesting no retornó resultados.");
        }
    }

    /**
     * El error del motor es un fallo, no un resultado. A skipped_symbols se añaden las monedas sin velas, que no llegan
     * al motor; si no se ha probado ninguna, el backtest falla en vez de acabar en un "success" vacío.
     */
    private String revisarResultado(String json, List<String> coins, Set<String> conVelas) {
        JsonObject resultado = JsonParser.parseString(json).getAsJsonObject();
        if (resultado.has("status") && "error".equals(resultado.get("status").getAsString())) {
            throw new StrategyExecutionException("Backtest falló: " + resultado.get("message").getAsString());
        }
        JsonArray sinProbar = resultado.has("skipped_symbols") ? resultado.getAsJsonArray("skipped_symbols")
                : new JsonArray();
        List<String> sinVelas = coins.stream().filter(c -> !conVelas.contains(c)).distinct().toList();
        sinVelas.forEach(sinProbar::add);

        if (resultado.has("stats") && resultado.getAsJsonArray("stats").isEmpty()) {
            String nombres = sinProbar.asList().stream().map(JsonElement::getAsString).collect(Collectors.joining(", "));
            throw new StrategyExecutionException(
                    "No se ha podido probar ninguna moneda por falta de datos o de modelo: " + nombres);
        }
        if (sinVelas.isEmpty()) {
            return json;
        }
        resultado.add("skipped_symbols", sinProbar);
        return resultado.toString();
    }

    private Map<String, ColumnasDeVelas> cargarDatosHistoricos(List<String> coins, String tf) {
        // LinkedHashMap: conserva el orden de -coins (logs y resultados deterministas)
        Map<String, ColumnasDeVelas> velasPorSimbolo = new LinkedHashMap<>();

        for (String symbol : coins) {
            ColumnasDeVelas velas = velaRepository.cargarColumnas(symbol, tf);

            if (velas.timestamp().length == 0) {
                log.warn("Aviso: No se encontraron velas para {} / {}", symbol, tf);
            } else {
                velasPorSimbolo.put(symbol, velas);
                log.debug("Cargadas {} velas para {}/{}", velas.timestamp().length, symbol, tf);
            }
        }

        return velasPorSimbolo;
    }

    @SuppressWarnings("java:S107")
    private String ejecutarMotorBacktest(String rutaEstrategia, String nombreEstrategia, String modelName,
            String timeframe, Map<String, ColumnasDeVelas> velasPorSimbolo, BigDecimal capitalAsignado,
            BigDecimal risk, boolean guardarTrades)
            throws StrategyExecutionException {
        Map<String, Object> payload = construirPayload(rutaEstrategia, timeframe, velasPorSimbolo, capitalAsignado,
                risk, nombreEstrategia, modelName, guardarTrades);

        return invocarMotorPythonConRetries(payload);
    }

    @SuppressWarnings("java:S107")
    private Map<String, Object> construirPayload(String ruta, String tf, Map<String, ColumnasDeVelas> velas,
            BigDecimal capitalAsignado, BigDecimal risk, String nombreEstrategia, String modelName,
            boolean guardarTrades) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("strategy_path", ruta);
        payload.put("strategy_name", nombreEstrategia);
        payload.put("timeframe", tf);
        payload.put("velas", velas);
        payload.put("capital", capitalAsignado.doubleValue());
        payload.put("risk_per_trade", risk.doubleValue());
        payload.put("escribir_trades", guardarTrades);
        if (modelName != null && !modelName.isBlank()) {
            payload.put("model_name", modelName);
        }
        return payload;
    }

    /**
     * Invoca el motor Python con timeout y destrucción de proceso en caso de error.
     * Soporte para MessagePack (próxima fase) manteniendo compatibilidad JSON.
     */
    private String invocarMotorPythonConRetries(Map<String, Object> payload) throws StrategyExecutionException {
        try {
            long startTime = System.currentTimeMillis();
            log.debug("Iniciando backtest para {} símbolo(s)", ((Map<?, ?>) payload.getOrDefault("velas", Map.of())).size());

            ConsoleLoader.getInstance().startSpinner("Ejecutando backtest, por favor espera...");
            PythonBridgeRequest<String> request = PythonBridgeRequest.<String>builder(PathConfig.ENGINE_BACKTEST_PATH)
                    .operationName("backtest")
                    .noTimeout()
                    // Un backtest fallido es determinista (estrategia, modelo, datos): reintentarlo solo
                    // repite el trabajo y duplicaría los trades que el motor añade al CSV.
                    .maxRetries(1)
                    // El motor explica sus fallos en la respuesta y sale con 1: hay que leerla.
                    .failOnNonZeroExit(false)
                    .stdinWriter(os -> escribirEnvelopeBacktest(os, payload))
                    .stdoutReader(this::parseResponseWithFallback)
                    .onStderrLine(line -> log.info("PY [backtest]: {}", line))
                    .build();

            String stdout = pythonBridgeFacade.execute(request);

            ConsoleLoader.getInstance().stopClear();
            long duration = System.currentTimeMillis() - startTime;
            log.info("Backtest completado en {} ms", duration);
            return stdout;
        } catch (PythonBridgeExecutionException e) {
            ConsoleLoader.getInstance().stopClear();
            throw new StrategyExecutionException("Backtest falló: " + e.getMessage(), e);
        } catch (StrategyExecutionException e) {
            throw e;
        } catch (Exception e) {
            log.error("Error inesperado en backtest: {}", e.getMessage(), e);
            ConsoleLoader.getInstance().stopClear();
            throw new StrategyExecutionException("Error inesperado: " + e.getMessage(), e);
        }
    }

    /**
     * Lee un flujo de entrada completo y lo convierte a String.
     */
    private void escribirEnvelopeBacktest(java.io.OutputStream outputStream, Map<String, Object> payload)
            throws IOException {
        IpcMessagePackCodec.writeEnvelope(outputStream, IpcMessageType.BACKTEST_REQUEST, payload);
    }

    private String leerEnvelopeBacktest(InputStream inputStream) throws IOException {
        Map<String, Object> envelope = IpcMessagePackCodec.readEnvelope(inputStream);
        Object payload = envelope.get("payload");
        return gson.toJson(payload == null ? Map.of() : payload);
    }

    private String parseResponseWithFallback(InputStream inputStream) throws IOException {
        return leerEnvelopeBacktest(inputStream);
    }
}