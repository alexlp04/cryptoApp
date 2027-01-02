package com.bottrading.backtesting.application;

import org.junit.jupiter.api.BeforeEach;
import com.bottrading.external.application.TablaExterna;
import com.bottrading.external.application.port.in.LeerDatosExternosUseCase;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import com.bottrading.backtesting.application.port.in.PeticionBacktest;
import com.bottrading.backtesting.application.port.out.BacktestPersistencePort;
import com.bottrading.backtesting.infrastructure.StatsCsvRepository;
import com.bottrading.market.application.port.out.VelaRepositoryPort;
import com.bottrading.shared.domain.ExchangeSimulado;
import com.bottrading.market.application.port.out.VelaRepositoryPort.ColumnasDeVelas;
import com.bottrading.shared.exceptions.DataFetchException;
import com.bottrading.shared.exceptions.StrategyExecutionException;
import com.bottrading.shared.exceptions.ValidationException;
import com.bottrading.shared.utils.ConsoleLoader;
import com.bottrading.shared.utils.PathConfig;
import com.bottrading.trading.infrastructure.bridge.PythonBridgeExecutionException;
import com.bottrading.trading.infrastructure.bridge.PythonBridgeFacade;
import com.bottrading.trading.infrastructure.bridge.PythonBridgeRequest;
import com.bottrading.trading.infrastructure.bridge.protocol.IpcMessagePackCodec;
import com.bottrading.trading.infrastructure.bridge.protocol.IpcMessageType;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import lombok.extern.slf4j.Slf4j;

@Slf4j
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class BacktestingServiceTest {

    @Mock
    private VelaRepositoryPort velaRepository;

    @Mock
    private BacktestPersistencePort backtestPersistencePort;

    @Mock
    private StatsCsvRepository statsCsvRepository;

    @Mock
    private PythonBridgeFacade pythonBridgeFacade;

    @Mock
    private LeerDatosExternosUseCase datosExternos;

    @BeforeEach
    void datosExternosDeMentira() {
        when(datosExternos.leer(any(), any())).thenReturn(new TablaExterna(List.of("funding"), List.of("BTC"), List.of("2024-01-31"), List.of(0.0003), List.of(5L)));
    }

    @InjectMocks
    private BacktestingService backtestingService;

    // ─── Constantes de test ──────────────────────────────────────────────────
    private static final String ESTRATEGIA = "RSISMAStrategy";
        private static final String TIMEFRAME = "1h";
        private static final String MODEL_NAME = "lightgbm";
    private static final BigDecimal CAPITAL = BigDecimal.valueOf(1000);
    private static final BigDecimal RISK = BigDecimal.valueOf(0.02);
    private static final String FAKE_STRATEGY_PATH = "/fake/strategies/RSISMAStrategy.py";
    private static final String FAKE_JSON_RESULTADO =
            "{\"stats\":[{\"symbol\":\"BTCUSDT\",\"timeframe\":\"1h\"}]}";

    private static final ColumnasDeVelas SIN_VELAS = new ColumnasDeVelas(new long[0], new double[0], new double[0],
            new double[0], new double[0], new double[0]);

    // ─── Helpers ─────────────────────────────────────────────────────────────
    private static PeticionBacktest peticion(String estrategia, String modelo, String tf, List<String> coins,
            BigDecimal capital, BigDecimal riesgo, boolean limpiar, boolean guardarTrades) {
        return new PeticionBacktest(estrategia, modelo, tf, coins, capital, riesgo, ExchangeSimulado.BIT2ME, null,
                null, limpiar, guardarTrades);
    }

    private ColumnasDeVelas crearVelaTest(String symbol) {
        return new ColumnasDeVelas(new long[] { 1704067200000L }, new double[] { 40000 }, new double[] { 40500 },
                new double[] { 39500 }, new double[] { 40200 }, new double[] { 100 });
    }

    // ─────────────────────────────────────────────────────────────────────────
    // CONSTRUCCIÓN
    // ─────────────────────────────────────────────────────────────────────────
    @Nested
    @DisplayName("CONSTRUCCIÓN: Instanciación del servicio")
    class ConstructionTests {

        @Test
        @DisplayName("✓ La instancia no debe ser nula con todas las dependencias inyectadas")
        void should_create_non_null_instance_when_all_dependencies_provided() {
            assertThat(backtestingService, is(notNullValue()));
        }

        @Test
        @DisplayName("✓ Debe aceptar todas las dependencias por constructor")
        void should_accept_constructor_with_four_dependencies() {
            BacktestingService sut = new BacktestingService(
                    velaRepository, backtestPersistencePort,
                    statsCsvRepository, pythonBridgeFacade, datosExternos);
            assertThat(sut, is(notNullValue()));
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // LIMPIEZA PREVIA
    // ─────────────────────────────────────────────────────────────────────────
    @Nested
    @DisplayName("ejecutarBacktest() — Limpieza previa de artefactos")
    class LimpiezaPreviaTests {

        @Test
        @DisplayName("✓ Debe llamar limpiarResultadosPrevios cuando la bandera es true")
        void should_call_limpiarResultadosPrevios_when_flag_is_true() throws PythonBridgeExecutionException {
            when(velaRepository.cargarColumnas(anyString(), anyString()))
                    .thenReturn(crearVelaTest("BTCUSDT"));

            ConsoleLoader consoleMock = mock(ConsoleLoader.class);
            try (MockedStatic<ConsoleLoader> consoleStatic = mockStatic(ConsoleLoader.class);
                 MockedStatic<PathConfig> pathStatic = mockStatic(PathConfig.class)) {

                consoleStatic.when(ConsoleLoader::getInstance).thenReturn(consoleMock);
                pathStatic.when(() -> PathConfig.getValidStrategyPath(ESTRATEGIA))
                        .thenReturn(FAKE_STRATEGY_PATH);
                doReturn(FAKE_JSON_RESULTADO).when(pythonBridgeFacade).execute(any());

                backtestingService.ejecutarBacktest(peticion(ESTRATEGIA, null, TIMEFRAME,
                        List.of("BTCUSDT"), CAPITAL, RISK, true, false));

                verify(backtestPersistencePort, times(1))
                        .limpiarResultadosPrevios(ESTRATEGIA);
            }
        }

        @Test
        @DisplayName("✓ No debe llamar limpiarResultadosPrevios cuando la bandera es false")
        void should_not_call_limpiarResultadosPrevios_when_flag_is_false() throws PythonBridgeExecutionException {
            when(velaRepository.cargarColumnas(anyString(), anyString()))
                    .thenReturn(crearVelaTest("BTCUSDT"));

            ConsoleLoader consoleMock = mock(ConsoleLoader.class);
            try (MockedStatic<ConsoleLoader> consoleStatic = mockStatic(ConsoleLoader.class);
                 MockedStatic<PathConfig> pathStatic = mockStatic(PathConfig.class)) {

                consoleStatic.when(ConsoleLoader::getInstance).thenReturn(consoleMock);
                pathStatic.when(() -> PathConfig.getValidStrategyPath(ESTRATEGIA))
                        .thenReturn(FAKE_STRATEGY_PATH);
                doReturn(FAKE_JSON_RESULTADO).when(pythonBridgeFacade).execute(any());

                backtestingService.ejecutarBacktest(peticion(ESTRATEGIA, null, TIMEFRAME,
                        List.of("BTCUSDT"), CAPITAL, RISK, false, false));

                verify(backtestPersistencePort, never())
                        .limpiarResultadosPrevios(anyString());
            }
        }

        @Test
        @DisplayName("✓ Debe pasar el nombre de estrategia correcto a limpiarResultadosPrevios")
        void should_pass_correct_strategy_name_to_limpiarResultadosPrevios() throws PythonBridgeExecutionException {
            String otraEstrategia = "ScalpingRSIStrategy";
            when(velaRepository.cargarColumnas(anyString(), anyString()))
                    .thenReturn(crearVelaTest("BTCUSDT"));

            ConsoleLoader consoleMock = mock(ConsoleLoader.class);
            try (MockedStatic<ConsoleLoader> consoleStatic = mockStatic(ConsoleLoader.class);
                 MockedStatic<PathConfig> pathStatic = mockStatic(PathConfig.class)) {

                consoleStatic.when(ConsoleLoader::getInstance).thenReturn(consoleMock);
                pathStatic.when(() -> PathConfig.getValidStrategyPath(otraEstrategia))
                        .thenReturn(FAKE_STRATEGY_PATH);
                doReturn(FAKE_JSON_RESULTADO).when(pythonBridgeFacade).execute(any());

                backtestingService.ejecutarBacktest(peticion(otraEstrategia, null, TIMEFRAME,
                        List.of("BTCUSDT"), CAPITAL, RISK, true, false));

                verify(backtestPersistencePort).limpiarResultadosPrevios(otraEstrategia);
            }
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // CARGA DE DATOS HISTÓRICOS
    // ─────────────────────────────────────────────────────────────────────────
    @Nested
    @DisplayName("ejecutarBacktest() — Carga de datos históricos")
    class CargaDatosHistoricosTests {

        @Test
        @DisplayName("✓ Debe abortar con error, sin invocar Python ni borrar resultados, cuando no hay coins")
        void should_abort_without_calling_python_when_coins_is_empty() throws PythonBridgeExecutionException {
            ConsoleLoader consoleMock = mock(ConsoleLoader.class);
            try (MockedStatic<ConsoleLoader> consoleStatic = mockStatic(ConsoleLoader.class);
                 MockedStatic<PathConfig> pathStatic = mockStatic(PathConfig.class)) {
                consoleStatic.when(ConsoleLoader::getInstance).thenReturn(consoleMock);
                pathStatic.when(() -> PathConfig.getValidStrategyPath(ESTRATEGIA)).thenReturn(FAKE_STRATEGY_PATH);

                assertThrows(DataFetchException.class, () -> backtestingService.ejecutarBacktest(peticion(
                        ESTRATEGIA, null, TIMEFRAME, Collections.emptyList(), CAPITAL, RISK, true, false)));

                verify(pythonBridgeFacade, never()).execute(any());
                verify(backtestPersistencePort, never()).limpiarResultadosPrevios(anyString());
                verifyNoInteractions(statsCsvRepository);
            }
        }

        @Test
        @DisplayName("✓ Sin velas en ningún símbolo aborta y conserva los resultados previos (#86)")
        void should_keep_previous_results_when_no_symbol_has_candles() throws PythonBridgeExecutionException {
            when(velaRepository.cargarColumnas(anyString(), anyString()))
                    .thenReturn(SIN_VELAS);
            ConsoleLoader consoleMock = mock(ConsoleLoader.class);
            try (MockedStatic<ConsoleLoader> consoleStatic = mockStatic(ConsoleLoader.class);
                 MockedStatic<PathConfig> pathStatic = mockStatic(PathConfig.class)) {
                consoleStatic.when(ConsoleLoader::getInstance).thenReturn(consoleMock);
                pathStatic.when(() -> PathConfig.getValidStrategyPath(ESTRATEGIA)).thenReturn(FAKE_STRATEGY_PATH);

                assertThrows(DataFetchException.class, () -> backtestingService.ejecutarBacktest(peticion(
                        ESTRATEGIA, null, TIMEFRAME, List.of("BTCUSDT"), CAPITAL, RISK, true, false)));

                verify(backtestPersistencePort, never()).limpiarResultadosPrevios(anyString());
                verify(pythonBridgeFacade, never()).execute(any());
            }
        }

        @Test
        @DisplayName("✓ Una estrategia inválida falla antes de borrar nada (#86)")
        void should_validate_strategy_before_cleaning_previous_results() {
            try (MockedStatic<PathConfig> pathStatic = mockStatic(PathConfig.class)) {
                pathStatic.when(() -> PathConfig.getValidStrategyPath("..")).thenThrow(new IllegalArgumentException("nombre inválido"));

                assertThrows(IllegalArgumentException.class, () -> backtestingService.ejecutarBacktest(peticion(
                        "..", null, TIMEFRAME, List.of("BTCUSDT"), CAPITAL, RISK, true, false)));

                verify(backtestPersistencePort, never()).limpiarResultadosPrevios(anyString());
            }
        }

        @Test
        @DisplayName("✓ Debe consultar el repositorio para cada símbolo de la lista")
        void should_query_repository_once_per_coin() throws PythonBridgeExecutionException {
            List<String> coins = List.of("BTCUSDT", "ETHUSDT", "BNBUSDT");
            when(velaRepository.cargarColumnas(anyString(), anyString()))
                    .thenReturn(crearVelaTest("BTCUSDT"));

            ConsoleLoader consoleMock = mock(ConsoleLoader.class);
            try (MockedStatic<ConsoleLoader> consoleStatic = mockStatic(ConsoleLoader.class);
                 MockedStatic<PathConfig> pathStatic = mockStatic(PathConfig.class)) {

                consoleStatic.when(ConsoleLoader::getInstance).thenReturn(consoleMock);
                pathStatic.when(() -> PathConfig.getValidStrategyPath(ESTRATEGIA))
                        .thenReturn(FAKE_STRATEGY_PATH);
                doReturn(FAKE_JSON_RESULTADO).when(pythonBridgeFacade).execute(any());

                backtestingService.ejecutarBacktest(peticion(ESTRATEGIA, null, TIMEFRAME,
                        coins, CAPITAL, RISK, false, false));

                verify(velaRepository, times(3))
                        .cargarColumnas(anyString(), eq(TIMEFRAME));
            }
        }

        @Test
        @DisplayName("✓ Debe pasar el símbolo y timeframe correctos al repositorio")
        void should_pass_correct_symbol_and_timeframe_to_repository() throws PythonBridgeExecutionException {
            String symbol = "SOLUSDT";
            String tf = "4h";
            when(velaRepository.cargarColumnas(anyString(), anyString()))
                    .thenReturn(crearVelaTest(symbol));

            ConsoleLoader consoleMock = mock(ConsoleLoader.class);
            try (MockedStatic<ConsoleLoader> consoleStatic = mockStatic(ConsoleLoader.class);
                 MockedStatic<PathConfig> pathStatic = mockStatic(PathConfig.class)) {

                consoleStatic.when(ConsoleLoader::getInstance).thenReturn(consoleMock);
                pathStatic.when(() -> PathConfig.getValidStrategyPath(ESTRATEGIA))
                        .thenReturn(FAKE_STRATEGY_PATH);
                doReturn(FAKE_JSON_RESULTADO).when(pythonBridgeFacade).execute(any());

                backtestingService.ejecutarBacktest(peticion(ESTRATEGIA, null, tf,
                        List.of(symbol), CAPITAL, RISK, false, false));

                verify(velaRepository)
                        .cargarColumnas(symbol, tf);
            }
        }

        @Test
        @DisplayName("✓ Debe invocar Python solo con los símbolos que tienen velas (#86)")
        void should_invoke_python_only_with_symbols_that_have_velas() throws PythonBridgeExecutionException {
            when(velaRepository.cargarColumnas("BTCUSDT", TIMEFRAME))
                    .thenReturn(SIN_VELAS);
            when(velaRepository.cargarColumnas("ETHUSDT", TIMEFRAME))
                    .thenReturn(crearVelaTest("ETHUSDT"));

            ConsoleLoader consoleMock = mock(ConsoleLoader.class);
            try (MockedStatic<ConsoleLoader> consoleStatic = mockStatic(ConsoleLoader.class);
                 MockedStatic<PathConfig> pathStatic = mockStatic(PathConfig.class)) {

                consoleStatic.when(ConsoleLoader::getInstance).thenReturn(consoleMock);
                pathStatic.when(() -> PathConfig.getValidStrategyPath(ESTRATEGIA))
                        .thenReturn(FAKE_STRATEGY_PATH);
                doReturn(FAKE_JSON_RESULTADO).when(pythonBridgeFacade).execute(any());

                backtestingService.ejecutarBacktest(peticion(ESTRATEGIA, null, TIMEFRAME,
                        List.of("BTCUSDT", "ETHUSDT"), CAPITAL, RISK, false, false));

                verify(pythonBridgeFacade, times(1)).execute(any());
            }
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // INVOCACIÓN PYTHON
    // ─────────────────────────────────────────────────────────────────────────
    @Nested
    @DisplayName("ejecutarBacktest() — Invocación del motor Python")
    class InvocacionPythonTests {

        @Test
        @DisplayName("✓ Debe llamar a pythonBridgeFacade.execute() exactamente una vez")
        void should_call_pythonBridgeFacade_execute_exactly_once() throws PythonBridgeExecutionException {
            when(velaRepository.cargarColumnas(anyString(), anyString()))
                    .thenReturn(crearVelaTest("BTCUSDT"));

            ConsoleLoader consoleMock = mock(ConsoleLoader.class);
            try (MockedStatic<ConsoleLoader> consoleStatic = mockStatic(ConsoleLoader.class);
                 MockedStatic<PathConfig> pathStatic = mockStatic(PathConfig.class)) {

                consoleStatic.when(ConsoleLoader::getInstance).thenReturn(consoleMock);
                pathStatic.when(() -> PathConfig.getValidStrategyPath(ESTRATEGIA))
                        .thenReturn(FAKE_STRATEGY_PATH);
                doReturn(FAKE_JSON_RESULTADO).when(pythonBridgeFacade).execute(any());

                backtestingService.ejecutarBacktest(peticion(ESTRATEGIA, null, TIMEFRAME,
                        List.of("BTCUSDT"), CAPITAL, RISK, false, false));

                verify(pythonBridgeFacade, times(1))
                        .execute(any(PythonBridgeRequest.class));
            }
        }

        @Test
        @DisplayName("✓ Debe lanzar StrategyExecutionException cuando el bridge falla")
        void should_throw_strategyExecutionException_when_bridge_fails() throws PythonBridgeExecutionException {
            when(velaRepository.cargarColumnas(anyString(), anyString()))
                    .thenReturn(crearVelaTest("BTCUSDT"));

            ConsoleLoader consoleMock = mock(ConsoleLoader.class);
            try (MockedStatic<ConsoleLoader> consoleStatic = mockStatic(ConsoleLoader.class);
                 MockedStatic<PathConfig> pathStatic = mockStatic(PathConfig.class)) {

                consoleStatic.when(ConsoleLoader::getInstance).thenReturn(consoleMock);
                pathStatic.when(() -> PathConfig.getValidStrategyPath(ESTRATEGIA))
                        .thenReturn(FAKE_STRATEGY_PATH);
                doThrow(new PythonBridgeExecutionException("Proceso Python terminó con error"))
                        .when(pythonBridgeFacade).execute(any());

                assertThrows(StrategyExecutionException.class, () ->
                        backtestingService.ejecutarBacktest(peticion(ESTRATEGIA, null, TIMEFRAME,
                                List.of("BTCUSDT"), CAPITAL, RISK, false, false)));
            }
        }

        @Test
        @DisplayName("✓ Debe lanzar StrategyExecutionException ante RuntimeException inesperada")
        void should_throw_strategyExecutionException_for_unexpected_runtime_error() throws PythonBridgeExecutionException {
            when(velaRepository.cargarColumnas(anyString(), anyString()))
                    .thenReturn(crearVelaTest("BTCUSDT"));

            ConsoleLoader consoleMock = mock(ConsoleLoader.class);
            try (MockedStatic<ConsoleLoader> consoleStatic = mockStatic(ConsoleLoader.class);
                 MockedStatic<PathConfig> pathStatic = mockStatic(PathConfig.class)) {

                consoleStatic.when(ConsoleLoader::getInstance).thenReturn(consoleMock);
                pathStatic.when(() -> PathConfig.getValidStrategyPath(ESTRATEGIA))
                        .thenReturn(FAKE_STRATEGY_PATH);
                doThrow(new RuntimeException("Error inesperado en el sistema"))
                        .when(pythonBridgeFacade).execute(any());

                assertThrows(StrategyExecutionException.class, () ->
                        backtestingService.ejecutarBacktest(peticion(ESTRATEGIA, null, TIMEFRAME,
                                List.of("BTCUSDT"), CAPITAL, RISK, false, false)));
            }
        }

        @Test
        @DisplayName("✓ No debe guardar estadísticas cuando Python retorna null")
        void should_not_save_stats_when_python_returns_null() throws PythonBridgeExecutionException {
            when(velaRepository.cargarColumnas(anyString(), anyString()))
                    .thenReturn(crearVelaTest("BTCUSDT"));

            ConsoleLoader consoleMock = mock(ConsoleLoader.class);
            try (MockedStatic<ConsoleLoader> consoleStatic = mockStatic(ConsoleLoader.class);
                 MockedStatic<PathConfig> pathStatic = mockStatic(PathConfig.class)) {

                consoleStatic.when(ConsoleLoader::getInstance).thenReturn(consoleMock);
                pathStatic.when(() -> PathConfig.getValidStrategyPath(ESTRATEGIA))
                        .thenReturn(FAKE_STRATEGY_PATH);
                doReturn(null).when(pythonBridgeFacade).execute(any());

                assertThrows(StrategyExecutionException.class, () -> backtestingService.ejecutarBacktest(peticion(
                        ESTRATEGIA, null, TIMEFRAME, List.of("BTCUSDT"), CAPITAL, RISK, false, false)));

                verify(statsCsvRepository, never())
                        .guardarEstadisticasDelBacktest(anyString(), anyString(), any(), anyString());
            }
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // PERSISTENCIA DE RESULTADOS
    // ─────────────────────────────────────────────────────────────────────────
    @Nested
    @DisplayName("ejecutarBacktest() — Persistencia de estadísticas")
    class PersistenciaResultadosTests {

        @Test
        @DisplayName("✓ Debe guardar estadísticas cuando Python retorna JSON válido")
        void should_save_stats_when_python_returns_valid_json() throws PythonBridgeExecutionException {
            when(velaRepository.cargarColumnas(anyString(), anyString()))
                    .thenReturn(crearVelaTest("BTCUSDT"));

            ConsoleLoader consoleMock = mock(ConsoleLoader.class);
            try (MockedStatic<ConsoleLoader> consoleStatic = mockStatic(ConsoleLoader.class);
                 MockedStatic<PathConfig> pathStatic = mockStatic(PathConfig.class)) {

                consoleStatic.when(ConsoleLoader::getInstance).thenReturn(consoleMock);
                pathStatic.when(() -> PathConfig.getValidStrategyPath(ESTRATEGIA))
                        .thenReturn(FAKE_STRATEGY_PATH);
                doReturn(FAKE_JSON_RESULTADO).when(pythonBridgeFacade).execute(any());

                backtestingService.ejecutarBacktest(peticion(ESTRATEGIA, null, TIMEFRAME,
                        List.of("BTCUSDT"), CAPITAL, RISK, false, false));

                verify(statsCsvRepository, times(1))
                        .guardarEstadisticasDelBacktest(ESTRATEGIA, TIMEFRAME, null, FAKE_JSON_RESULTADO);
            }
        }

        @Test
        @DisplayName("✓ Debe propagar el nombre del modelo al repositorio de stats")
        void should_pass_model_name_to_stats_repository() throws PythonBridgeExecutionException {
            when(velaRepository.cargarColumnas(anyString(), anyString()))
                    .thenReturn(crearVelaTest("BTCUSDT"));

            ConsoleLoader consoleMock = mock(ConsoleLoader.class);
            try (MockedStatic<ConsoleLoader> consoleStatic = mockStatic(ConsoleLoader.class);
                 MockedStatic<PathConfig> pathStatic = mockStatic(PathConfig.class)) {

                consoleStatic.when(ConsoleLoader::getInstance).thenReturn(consoleMock);
                pathStatic.when(() -> PathConfig.getValidStrategyPath(ESTRATEGIA))
                        .thenReturn(FAKE_STRATEGY_PATH);
                doReturn(FAKE_JSON_RESULTADO).when(pythonBridgeFacade).execute(any());

                backtestingService.ejecutarBacktest(peticion(ESTRATEGIA, MODEL_NAME, TIMEFRAME,
                        List.of("BTCUSDT"), CAPITAL, RISK, false, false));

                verify(statsCsvRepository, times(1))
                        .guardarEstadisticasDelBacktest(ESTRATEGIA, TIMEFRAME, MODEL_NAME, FAKE_JSON_RESULTADO);
            }
        }

        @Test
        @DisplayName("✓ No debe guardar estadísticas cuando Python retorna cadena vacía")
        void should_not_save_stats_when_python_returns_empty_string() throws PythonBridgeExecutionException {
            when(velaRepository.cargarColumnas(anyString(), anyString()))
                    .thenReturn(crearVelaTest("BTCUSDT"));

            ConsoleLoader consoleMock = mock(ConsoleLoader.class);
            try (MockedStatic<ConsoleLoader> consoleStatic = mockStatic(ConsoleLoader.class);
                 MockedStatic<PathConfig> pathStatic = mockStatic(PathConfig.class)) {

                consoleStatic.when(ConsoleLoader::getInstance).thenReturn(consoleMock);
                pathStatic.when(() -> PathConfig.getValidStrategyPath(ESTRATEGIA))
                        .thenReturn(FAKE_STRATEGY_PATH);
                doReturn("").when(pythonBridgeFacade).execute(any());

                assertThrows(StrategyExecutionException.class, () -> backtestingService.ejecutarBacktest(peticion(
                        ESTRATEGIA, null, TIMEFRAME, List.of("BTCUSDT"), CAPITAL, RISK, false, false)));

                verify(statsCsvRepository, never())
                        .guardarEstadisticasDelBacktest(anyString(), anyString(), any(), anyString());
            }
        }

        @Test
        @DisplayName("✓ Debe pasar la estrategia y timeframe correctos al repositorio de stats")
        void should_pass_correct_strategy_and_timeframe_to_stats_repository() throws PythonBridgeExecutionException {
            String estrategia = "ToggleStrategy";
            String tf = "4h";
            when(velaRepository.cargarColumnas(anyString(), anyString()))
                    .thenReturn(crearVelaTest("ETHUSDT"));

            ConsoleLoader consoleMock = mock(ConsoleLoader.class);
            try (MockedStatic<ConsoleLoader> consoleStatic = mockStatic(ConsoleLoader.class);
                 MockedStatic<PathConfig> pathStatic = mockStatic(PathConfig.class)) {

                consoleStatic.when(ConsoleLoader::getInstance).thenReturn(consoleMock);
                pathStatic.when(() -> PathConfig.getValidStrategyPath(estrategia))
                        .thenReturn(FAKE_STRATEGY_PATH);
                doReturn(FAKE_JSON_RESULTADO).when(pythonBridgeFacade).execute(any());

                backtestingService.ejecutarBacktest(peticion(estrategia, null, tf,
                        List.of("ETHUSDT"), CAPITAL, RISK, false, false));

                verify(statsCsvRepository)
                        .guardarEstadisticasDelBacktest(estrategia, tf, null, FAKE_JSON_RESULTADO);
            }
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // PORTFOLIO MULTI-COIN
    // ─────────────────────────────────────────────────────────────────────────
    @Nested
    @DisplayName("ejecutarBacktest() — Portfolio multi-coin")
    class PortfolioMultiCoinTests {

        @Test
        @DisplayName("✓ Debe cargar velas de todos los símbolos del portfolio")
        void should_load_velas_for_all_portfolio_coins() throws PythonBridgeExecutionException {
            when(velaRepository.cargarColumnas("BTCUSDT", TIMEFRAME))
                    .thenReturn(crearVelaTest("BTCUSDT"));
            when(velaRepository.cargarColumnas("ETHUSDT", TIMEFRAME))
                    .thenReturn(crearVelaTest("ETHUSDT"));

            ConsoleLoader consoleMock = mock(ConsoleLoader.class);
            try (MockedStatic<ConsoleLoader> consoleStatic = mockStatic(ConsoleLoader.class);
                 MockedStatic<PathConfig> pathStatic = mockStatic(PathConfig.class)) {

                consoleStatic.when(ConsoleLoader::getInstance).thenReturn(consoleMock);
                pathStatic.when(() -> PathConfig.getValidStrategyPath(ESTRATEGIA))
                        .thenReturn(FAKE_STRATEGY_PATH);
                doReturn(FAKE_JSON_RESULTADO).when(pythonBridgeFacade).execute(any());

                backtestingService.ejecutarBacktest(peticion(ESTRATEGIA, null, TIMEFRAME,
                        List.of("BTCUSDT", "ETHUSDT"), CAPITAL, RISK, false, false));

                verify(velaRepository).cargarColumnas("BTCUSDT", TIMEFRAME);
                verify(velaRepository).cargarColumnas("ETHUSDT", TIMEFRAME);
            }
        }

        @Test
        @DisplayName("✓ Debe invocar Python una sola vez aunque el portfolio tenga varias monedas")
        void should_invoke_python_once_regardless_of_portfolio_size() throws PythonBridgeExecutionException {
            List<String> coins = List.of("BTCUSDT", "ETHUSDT", "BNBUSDT");
            when(velaRepository.cargarColumnas(anyString(), anyString()))
                    .thenReturn(crearVelaTest("BTCUSDT"));

            ConsoleLoader consoleMock = mock(ConsoleLoader.class);
            try (MockedStatic<ConsoleLoader> consoleStatic = mockStatic(ConsoleLoader.class);
                 MockedStatic<PathConfig> pathStatic = mockStatic(PathConfig.class)) {

                consoleStatic.when(ConsoleLoader::getInstance).thenReturn(consoleMock);
                pathStatic.when(() -> PathConfig.getValidStrategyPath(ESTRATEGIA))
                        .thenReturn(FAKE_STRATEGY_PATH);
                doReturn(FAKE_JSON_RESULTADO).when(pythonBridgeFacade).execute(any());

                backtestingService.ejecutarBacktest(peticion(ESTRATEGIA, null, TIMEFRAME,
                        coins, CAPITAL, RISK, false, false));

                verify(pythonBridgeFacade, times(1)).execute(any());
            }
        }

        @Test
        @DisplayName("✓ Debe invocar Python con datos parciales cuando solo algunos símbolos tienen velas")
        void should_invoke_python_with_partial_data_when_some_symbols_have_no_velas() throws PythonBridgeExecutionException {
            when(velaRepository.cargarColumnas("BTCUSDT", TIMEFRAME))
                    .thenReturn(crearVelaTest("BTCUSDT"));
            when(velaRepository.cargarColumnas("UNKNOWNUSDT", TIMEFRAME))
                    .thenReturn(SIN_VELAS);

            ConsoleLoader consoleMock = mock(ConsoleLoader.class);
            try (MockedStatic<ConsoleLoader> consoleStatic = mockStatic(ConsoleLoader.class);
                 MockedStatic<PathConfig> pathStatic = mockStatic(PathConfig.class)) {

                consoleStatic.when(ConsoleLoader::getInstance).thenReturn(consoleMock);
                pathStatic.when(() -> PathConfig.getValidStrategyPath(ESTRATEGIA))
                        .thenReturn(FAKE_STRATEGY_PATH);
                doReturn(FAKE_JSON_RESULTADO).when(pythonBridgeFacade).execute(any());

                backtestingService.ejecutarBacktest(peticion(ESTRATEGIA, null, TIMEFRAME,
                        List.of("BTCUSDT", "UNKNOWNUSDT"), CAPITAL, RISK, false, false));

                verify(pythonBridgeFacade, times(1)).execute(any());
            }
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // PUERTOS DE ENTRADA / CONTRATO DE INTERFAZ
    // ─────────────────────────────────────────────────────────────────────────
    @Nested
    @DisplayName("Contrato de interfaz ExecuteBacktestUseCase")
    class ContratoPuertoEntradaTests {

        @Test
        @DisplayName("✓ BacktestingService debe implementar ExecuteBacktestUseCase")
        void should_implement_executeBacktestUseCase_interface() {
            assertThat(backtestingService instanceof
                    com.bottrading.backtesting.application.port.in.ExecuteBacktestUseCase,
                    is(true));
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // RESPUESTA DEL MOTOR
    // ─────────────────────────────────────────────────────────────────────────
    @Nested
    @DisplayName("ejecutarBacktest() — Respuesta del motor (#185)")
    class RespuestaDelMotorTests {

        /** Lanza un backtest en el que solo BTCUSDT y ETHUSDT tienen velas y el motor contesta 'respuesta'. */
        private String ejecutar(String respuesta, List<String> coins) throws PythonBridgeExecutionException {
            when(velaRepository.cargarColumnas(anyString(), anyString())).thenReturn(SIN_VELAS);
            when(velaRepository.cargarColumnas("BTCUSDT", TIMEFRAME)).thenReturn(crearVelaTest("BTCUSDT"));
            when(velaRepository.cargarColumnas("ETHUSDT", TIMEFRAME)).thenReturn(crearVelaTest("ETHUSDT"));
            ConsoleLoader consoleMock = mock(ConsoleLoader.class);
            try (MockedStatic<ConsoleLoader> consoleStatic = mockStatic(ConsoleLoader.class);
                 MockedStatic<PathConfig> pathStatic = mockStatic(PathConfig.class)) {
                consoleStatic.when(ConsoleLoader::getInstance).thenReturn(consoleMock);
                pathStatic.when(() -> PathConfig.getValidStrategyPath(ESTRATEGIA)).thenReturn(FAKE_STRATEGY_PATH);
                doReturn(respuesta).when(pythonBridgeFacade).execute(any());

                return backtestingService.ejecutarBacktest(peticion(ESTRATEGIA, null, TIMEFRAME, coins, CAPITAL, RISK,
                        false, false));
            }
        }

        @Test
        @DisplayName("✓ Las monedas sin velas se añaden a las que el motor no ha podido probar")
        void las_monedas_sin_velas_salen_en_skipped_symbols() throws PythonBridgeExecutionException {
            String json = ejecutar("{\"status\":\"success\",\"total_trades\":0,\"stats\":[{\"symbol\":\"BTCUSDT\"}],"
                    + "\"skipped_symbols\":[\"ETHUSDT\"]}", List.of("BTCUSDT", "ETHUSDT", "SOLUSDT"));

            assertThat(json, is("{\"status\":\"success\",\"total_trades\":0,\"stats\":[{\"symbol\":\"BTCUSDT\"}],"
                    + "\"skipped_symbols\":[\"ETHUSDT\",\"SOLUSDT\"]}"));
        }

        @Test
        @DisplayName("✓ Si no se prueba ninguna moneda falla, las nombra y no guarda resultados")
        void si_no_se_prueba_ninguna_falla_nombrandolas() {
            StrategyExecutionException e = assertThrows(StrategyExecutionException.class, () -> ejecutar(
                    "{\"status\":\"success\",\"stats\":[],\"skipped_symbols\":[\"BTCUSDT\"]}",
                    List.of("BTCUSDT", "SOLUSDT")));

            assertThat(e.getMessage(), is("No se ha podido probar ninguna moneda por falta de datos o de modelo: "
                    + "BTCUSDT, SOLUSDT"));
            verifyNoInteractions(statsCsvRepository);
        }

        @Test
        @DisplayName("✓ El motivo que da el motor al fallar llega tal cual, aunque salga con código 1")
        void el_error_del_motor_llega_con_su_motivo() throws Exception {
            when(velaRepository.cargarColumnas(anyString(), anyString())).thenReturn(crearVelaTest("BTCUSDT"));
            ByteArrayOutputStream respuesta = new ByteArrayOutputStream();
            IpcMessagePackCodec.writeEnvelope(respuesta, IpcMessageType.ERROR,
                    Map.of("status", "error", "message", "Backtest engine error: falta la columna rsi"));
            when(pythonBridgeFacade.execute(any())).thenAnswer(llamada -> {
                PythonBridgeRequest<String> peticion = llamada.getArgument(0);
                // Con esto a true el puente tira la respuesta al ver que el motor sale con código 1.
                assertThat(peticion.failOnNonZeroExit(), is(false));
                return peticion.stdoutReader().apply(new ByteArrayInputStream(respuesta.toByteArray()));
            });
            ConsoleLoader consoleMock = mock(ConsoleLoader.class);
            try (MockedStatic<ConsoleLoader> consoleStatic = mockStatic(ConsoleLoader.class);
                 MockedStatic<PathConfig> pathStatic = mockStatic(PathConfig.class)) {
                consoleStatic.when(ConsoleLoader::getInstance).thenReturn(consoleMock);
                pathStatic.when(() -> PathConfig.getValidStrategyPath(ESTRATEGIA)).thenReturn(FAKE_STRATEGY_PATH);

                StrategyExecutionException e = assertThrows(StrategyExecutionException.class,
                        () -> backtestingService.ejecutarBacktest(peticion(ESTRATEGIA, null, TIMEFRAME, List.of("BTCUSDT"),
                                CAPITAL, RISK, false, false)));

                assertThat(e.getMessage(), is("Backtest falló: Backtest engine error: falta la columna rsi"));
                verifyNoInteractions(statsCsvRepository);
            }
        }
    }

    @Nested
    @DisplayName("Backtest de cartera: payload y respuesta")
    class CarteraTests {

        private final Map<String, Object> enviado = new HashMap<>();

        /** Ejecuta con un motor falso que apunta el payload recibido y contesta con {@code respuesta}. */
        private String ejecutar(ExchangeSimulado exchange, LocalDate desde, LocalDate hasta,
                Map<String, Object> respuesta) throws Exception {
            when(velaRepository.cargarColumnas(anyString(), anyString())).thenReturn(crearVelaTest("BTCUSDT"));
            ByteArrayOutputStream salida = new ByteArrayOutputStream();
            IpcMessagePackCodec.writeEnvelope(salida, IpcMessageType.BACKTEST_REQUEST, respuesta);
            when(pythonBridgeFacade.execute(any())).thenAnswer(llamada -> {
                PythonBridgeRequest<String> peticion = llamada.getArgument(0);
                ByteArrayOutputStream entrada = new ByteArrayOutputStream();
                peticion.stdinWriter().accept(entrada);
                Map<?, ?> payload = (Map<?, ?>) IpcMessagePackCodec
                        .readEnvelope(new ByteArrayInputStream(entrada.toByteArray())).get("payload");
                payload.forEach((clave, valor) -> enviado.put((String) clave, valor));
                return peticion.stdoutReader().apply(new ByteArrayInputStream(salida.toByteArray()));
            });
            ConsoleLoader consoleMock = mock(ConsoleLoader.class);
            try (MockedStatic<ConsoleLoader> consoleStatic = mockStatic(ConsoleLoader.class);
                 MockedStatic<PathConfig> pathStatic = mockStatic(PathConfig.class)) {
                consoleStatic.when(ConsoleLoader::getInstance).thenReturn(consoleMock);
                pathStatic.when(() -> PathConfig.getValidStrategyPath(ESTRATEGIA)).thenReturn(FAKE_STRATEGY_PATH);
                return backtestingService.ejecutarBacktest(new PeticionBacktest(ESTRATEGIA, null, TIMEFRAME,
                        List.of("BTCUSDT"), CAPITAL, RISK, exchange, desde, hasta, false, false));
            }
        }

        @Test
        @DisplayName("El payload lleva la comisión del exchange y las fechas")
        void payload_con_comision_y_fechas() throws Exception {
            ejecutar(ExchangeSimulado.BITVAVO, LocalDate.of(2023, 1, 1), LocalDate.of(2024, 12, 31),
                    Map.of("stats", List.of(Map.of("symbol", "BTCUSDT"))));

            assertThat(enviado.get("fee_rate"), is(0.0025));
            assertThat(enviado.get("desde"), is("2023-01-01"));
            assertThat(enviado.get("hasta"), is("2024-12-31"));
        }

        @Test
        @DisplayName("Sin fechas no van las claves")
        void payload_sin_fechas() throws Exception {
            ejecutar(ExchangeSimulado.BIT2ME, null, null, Map.of("stats", List.of(Map.of("symbol", "BTCUSDT"))));

            assertThat(enviado.get("fee_rate"), is(0.006));
            assertThat(enviado.containsKey("desde"), is(false));
            assertThat(enviado.containsKey("hasta"), is(false));
        }

        @Test
        @DisplayName("La cartera se devuelve entera, también los valores nulos")
        void la_cartera_no_pierde_los_nulos() throws Exception {
            Map<String, Object> cartera = new HashMap<>();
            cartera.put("anual_pct", null);
            cartera.put("comision", 0.006);

            String json = ejecutar(ExchangeSimulado.BIT2ME, null, null,
                    Map.of("stats", List.of(Map.of("symbol", "BTCUSDT")), "cartera", cartera));

            JsonObject devuelta = JsonParser.parseString(json).getAsJsonObject().getAsJsonObject("cartera");
            assertThat(devuelta.has("anual_pct"), is(true));
            assertThat(devuelta.get("anual_pct").isJsonNull(), is(true));
        }

        @Test
        @DisplayName("Una fecha inicial posterior a la final se rechaza antes de cargar velas")
        void desde_posterior_a_hasta() {
            assertThrows(ValidationException.class,
                    () -> ejecutar(ExchangeSimulado.BIT2ME, LocalDate.of(2024, 1, 2), LocalDate.of(2024, 1, 1), Map.of()));

            verifyNoInteractions(velaRepository, pythonBridgeFacade);
        }
    }

    @Test
    @DisplayName("El payload lleva los datos externos de todos los símbolos pedidos, con todo el histórico (#192)")
    void payload_con_datos_externos() throws Exception {
        when(velaRepository.cargarColumnas("BTCUSDT", TIMEFRAME)).thenReturn(crearVelaTest("BTCUSDT"));
        when(velaRepository.cargarColumnas("ETHUSDT", TIMEFRAME)).thenReturn(SIN_VELAS);
        doReturn(FAKE_JSON_RESULTADO).when(pythonBridgeFacade).execute(any());

        try (MockedStatic<ConsoleLoader> consoleStatic = mockStatic(ConsoleLoader.class);
             MockedStatic<PathConfig> pathStatic = mockStatic(PathConfig.class)) {
            consoleStatic.when(ConsoleLoader::getInstance).thenReturn(mock(ConsoleLoader.class));
            pathStatic.when(() -> PathConfig.getValidStrategyPath(ESTRATEGIA)).thenReturn(FAKE_STRATEGY_PATH);

            backtestingService.ejecutarBacktest(peticion(ESTRATEGIA, null, TIMEFRAME,
                    List.of("BTCUSDT", "ETHUSDT"), CAPITAL, RISK, false, false));
        }

        org.mockito.ArgumentCaptor<com.bottrading.trading.infrastructure.bridge.PythonBridgeRequest<?>> captor =
                org.mockito.ArgumentCaptor.forClass(com.bottrading.trading.infrastructure.bridge.PythonBridgeRequest.class);
        verify(pythonBridgeFacade).execute(captor.capture());
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        captor.getValue().stdinWriter().accept(out);
        java.util.Map<?, ?> payload = (java.util.Map<?, ?>) com.bottrading.trading.infrastructure.bridge.protocol
                .IpcMessagePackCodec.readEnvelope(new java.io.ByteArrayInputStream(out.toByteArray())).get("payload");
        assertThat(((java.util.Map<?, ?>) payload.get("external_data")).get("nombre"), is(List.of("funding")));
        verify(datosExternos).leer(List.of("BTCUSDT", "ETHUSDT"), null);
    }
}
