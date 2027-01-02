package com.bottrading.interfaces.cli.commands;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.bottrading.backtesting.application.port.in.ExecuteBacktestUseCase;
import com.bottrading.backtesting.application.port.in.PeticionBacktest;
import com.bottrading.external.application.port.in.ActualizarDatosExternosUseCase;
import com.bottrading.interfaces.cli.CliCommandContext;
import com.bottrading.shared.domain.ExchangeSimulado;
import com.bottrading.shared.exceptions.ValidationException;
import com.bottrading.market.application.port.in.FetchMarketDataUseCase;
import com.bottrading.strategy.application.port.in.StrategyLifecycleUseCase;
import com.bottrading.training.application.port.in.OptimizeModelUseCase;
import com.bottrading.training.application.port.in.TrainModelUseCase;
import com.bottrading.user.domain.Usuario;
import com.bottrading.user.infrastructure.SessionManager;

/** Comandos de datos, IA y trading: lo que el usuario escribe llega bien a los servicios, y lo mal escrito no. */
class CliDataCommandsTest {

    private final List<String> out = new ArrayList<>();
    private final ActualizarDatosExternosUseCase externos = mock(ActualizarDatosExternosUseCase.class);
    private final SessionManager session = mock(SessionManager.class);
    private final FetchMarketDataUseCase fetch = mock(FetchMarketDataUseCase.class);
    private final TrainModelUseCase train = mock(TrainModelUseCase.class);
    private final ExecuteBacktestUseCase backtest = mock(ExecuteBacktestUseCase.class);
    private final StrategyLifecycleUseCase lifecycle = mock(StrategyLifecycleUseCase.class);

    @BeforeEach
    void login() {
        when(session.isLoggedIn()).thenReturn(true);
        Usuario u = mock(Usuario.class);
        when(u.getId()).thenReturn(5L);
        when(session.getCurrentUser()).thenReturn(u);
    }

    private CliCommandContext context(String input) throws Exception {
        return CliTestContexts.create(input, out::add, 4, session, 5, lifecycle, 8, backtest, 10, train, 13, fetch,
                15, externos);
    }

    private boolean said(String fragment) {
        return out.stream().anyMatch(l -> l.contains(fragment));
    }

    private static String[] cmd(String line) {
        return line.split(" ");
    }

    @Test
    @DisplayName("fetch: descarga cada moneda pedida con el timeframe dado")
    void fetch_downloads_each_coin() throws Exception {
        new FetchCommand().execute(cmd("fetch -tf 1h -coins BTCUSDT ETHUSDT -d 30"), context(""));

        verify(fetch).fullRefresh("BTCUSDT", "1h", 30);
        verify(fetch).fullRefresh("ETHUSDT", "1h", 30);
    }

    @Test
    @DisplayName("fetch: pone al día los datos externos una sola vez, también con dos monedas (#192)")
    void fetch_updates_external_data_once() throws Exception {
        new FetchCommand().execute(cmd("fetch -tf 1h -coins BTCUSDT ETHUSDT"), context(""));

        verify(externos, times(1)).ponerAlDia();
        assertTrue(said("Actualizando datos externos"));
    }

    @Test
    @DisplayName("fetch --detect-gaps también los pone al día (#192)")
    void fetch_gap_mode_updates_external_data() throws Exception {
        new FetchCommand().execute(cmd("fetch BTCUSDT 1h --detect-gaps"), context(""));

        verify(externos, times(1)).ponerAlDia();
    }

    @Test
    @DisplayName("fetch: el fallo de una fuente se dice y las velas se descargan igual (#192)")
    void fetch_reports_external_failures() throws Exception {
        when(externos.ponerAlDia()).thenReturn(Map.of("fred", "HTTP 500", "coinmetrics", "sin respuesta"));

        new FetchCommand().execute(cmd("fetch BTCUSDT 4h"), context(""));

        verify(fetch).fullRefresh(eq("BTCUSDT"), eq("4h"), isNull());
        assertTrue(said("fred: HTTP 500"));
        assertTrue(said("coinmetrics: sin respuesta"));
    }

    @Test
    @DisplayName("fetch: la forma posicional <moneda> <timeframe> equivale a la de opciones")
    void fetch_positional_form() throws Exception {
        new FetchCommand().execute(cmd("fetch BTCUSDT 4h"), context(""));

        verify(fetch).fullRefresh(eq("BTCUSDT"), eq("4h"), isNull());
    }

    @Test
    @DisplayName("fetch: sin timeframe o monedas muestra el uso, y -d 0 lo rechaza el parser sin descargar")
    void fetch_rejects_bad_input() throws Exception {
        new FetchCommand().execute(cmd("fetch"), context(""));
        assertTrue(said("Uso: fetch"));

        new FetchCommand().execute(cmd("fetch -tf 1h -coins BTCUSDT -d 0"), context(""));
        assertTrue(said("-days debe ser un entero positivo"));
        verify(fetch, never()).fullRefresh(anyString(), anyString(), any());
        verify(externos, never()).ponerAlDia();
    }

    @Test
    @DisplayName("fetch --detect-gaps sin datos previos lo dice y no rellena nada")
    void fetch_gap_mode_without_data() throws Exception {
        when(fetch.findOldestTimestamp("BTCUSDT", "1h")).thenReturn(null);

        new FetchCommand().execute(cmd("fetch BTCUSDT 1h --detect-gaps"), context(""));

        assertTrue(said("No hay datos existentes"));
        verify(fetch, never()).fillGapRange(anyString(), anyString(), anyLong(), anyLong());
    }

    @Test
    @DisplayName("train: lleva modelo, timeframe, moneda, días y estrategia al servicio y muestra su resultado")
    void train_passes_arguments() throws Exception {
        when(train.entrenarModelo(anyString(), anyString(), anyString(), anyInt(), any(), any()))
                .thenReturn("F1: 55%");

        new TrainCommand().execute(
                cmd("train -model random_forest -tf 1h -coins BTCUSDT -strategy StressTestStrategy -d 90"), context(""));

        verify(train).entrenarModelo(eq("random_forest"), eq("1h"), eq("BTCUSDT"), eq(90), any(),
                eq("StressTestStrategy"));
        assertTrue(said("F1: 55%"));
    }

    @Test
    @DisplayName("train: faltan argumentos o hay varias monedas → no entrena")
    void train_rejects_bad_input() throws Exception {
        new TrainCommand().execute(cmd("train -model random_forest"), context(""));
        assertTrue(said("Uso: train"));

        new TrainCommand().execute(cmd("train -model rf -tf 1h -coins BTCUSDT ETHUSDT -d 30"), context(""));

        verify(train, never()).entrenarModelo(anyString(), anyString(), anyString(), anyInt(), any(), any());
    }

    @Test
    @DisplayName("backtest: pide capital, riesgo y opciones, y lanza el caso de uso con ellos")
    void backtest_runs_with_prompts() throws Exception {
        new BacktestCommand().execute(cmd("backtest -strategy EmaCross -tf 4h -coins BTCUSDT"),
                context("10000\n0.02\ns\nn\n"));

        verify(backtest).ejecutarBacktest(new PeticionBacktest("EmaCross", null, "4h", List.of("BTCUSDT"),
                new BigDecimal("10000"), new BigDecimal("0.02"), ExchangeSimulado.BIT2ME, null, null, true, false));
        assertTrue(said("Backtest finalizado"));
    }

    @Test
    @DisplayName("backtest: sin -strategy muestra el uso, y un fallo del servicio se muestra sin tumbar la CLI")
    void backtest_errors() throws Exception {
        new BacktestCommand().execute(cmd("backtest -model rf -tf 4h -coins BTCUSDT"), context(""));
        assertTrue(said("Uso: backtest"));  // sin -strategy ni siquiera llega a pedir el modelo
        verify(backtest, never()).ejecutarBacktest(any());

        doThrow(new IllegalStateException("sin datos")).when(backtest)
                .ejecutarBacktest(any());
        CliCommandContext contexto = context("10000\n0.02\nn\nn\n");
        // El error lo enseña AppBot; tragárselo aquí hacía que 'test' contase como bueno un backtest fallido.
        assertThrows(IllegalStateException.class, () -> new BacktestCommand()
                .execute(cmd("backtest -strategy EmaCross -tf 4h -coins BTCUSDT"), contexto));
    }

    @Test
    @DisplayName("backtest: dice qué monedas no se han podido probar (#185)")
    void backtest_names_the_skipped_coins() throws Exception {
        when(backtest.ejecutarBacktest(any()))
                .thenReturn("{\"stats\":[{}],\"skipped_symbols\":[\"ETHUSDT\"]}");

        new BacktestCommand().execute(cmd("backtest -strategy EmaCross -tf 4h -coins BTCUSDT ETHUSDT"),
                context("10000\n0.02\nn\nn\n"));

        assertTrue(said("Sin probar por falta de datos o de modelo: ETHUSDT"));
    }

    private static final String CARTERA = """
            {"stats":[{"symbol":"BTCUSDT","op_totales":30,"retorno_total":2500.456},
                      {"symbol":"ETHUSDT","op_totales":12,"retorno_total":-310.2}],
             "cartera":{"simbolos":["BTCUSDT","ETHUSDT"],"fecha_inicio":"2023-01-01T00:00:00+00:00",
               "fecha_fin":"2024-12-31T12:00:00+00:00","comision":0.0025,"capital_inicial":10000,
               "capital_final":12190.256,"ganancia_pct":21.90256,"anual_pct":10.4,"sharpe":0.854,
               "peor_caida_pct":18,"operaciones":42,"comisiones":512.3,"rechazadas_riesgo":3,
               "rechazadas_capital":1,
               "mantener":{"ganancia_pct":80.1,"anual_pct":34.2,"sharpe":0.7,"peor_caida_pct":45.5},
               "anios":[{"anio":2023,"ganancia_pct":12.5,"peor_caida_pct":9,"operaciones":20,
                         "mantener_pct":60,"mantener_caida_pct":22},
                        {"anio":2024,"ganancia_pct":-4.25,"peor_caida_pct":18,"operaciones":22,
                         "mantener_pct":12.5,"mantener_caida_pct":45.5}]}}
            """;

    @Test
    @DisplayName("backtest: pasa el exchange y las fechas, y enseña la cartera, los años y cada moneda (#189)")
    void backtest_prints_the_portfolio() throws Exception {
        when(backtest.ejecutarBacktest(any())).thenReturn(CARTERA);

        new BacktestCommand().execute(cmd("backtest -strategy EmaCross -tf 4h -coins BTCUSDT ETHUSDT "
                + "-exchange bitvavo -desde 2023-01-01 -hasta 2024-12-31"), context("10000\n0.02\nn\nn\n"));

        verify(backtest).ejecutarBacktest(new PeticionBacktest("EmaCross", null, "4h", List.of("BTCUSDT", "ETHUSDT"),
                new BigDecimal("10000"), new BigDecimal("0.02"), ExchangeSimulado.BITVAVO, LocalDate.of(2023, 1, 1),
                LocalDate.of(2024, 12, 31), false, false));
        String texto = String.join("\n", out);
        assertTrue(texto.contains("2023-01-01 a 2024-12-31"), texto);
        assertTrue(texto.contains("0.25 % por compra o venta"), texto);
        assertTrue(texto.matches("(?s).*Ganancia total +21\\.90 % +80\\.10 %.*"), texto);
        assertTrue(texto.matches("(?s).*Comisiones pagadas: 512\\.30.*"), texto);
        assertTrue(texto.contains("Compras rechazadas: 3 por riesgo, 1 por falta de dinero"), texto);
        assertTrue(texto.matches("(?s).*2023 +12\\.50 % +9\\.00 % +20 +60\\.00 % +22\\.00 %.*"), texto);
        assertTrue(texto.matches("(?s).*2024 +-4\\.25 % +18\\.00 % +22 +12\\.50 % +45\\.50 %.*"), texto);
        assertTrue(texto.matches("(?s).*BTCUSDT +30 +2500\\.46.*"), texto);
        assertTrue(texto.matches("(?s).*ETHUSDT +12 +-310\\.20.*"), texto);
    }

    @Test
    @DisplayName("backtest: con menos de un año no hay ganancia anual y no se imprime «null» (#189)")
    void backtest_without_yearly_gain() throws Exception {
        when(backtest.ejecutarBacktest(any())).thenReturn(CARTERA.replace("\"anual_pct\":10.4", "\"anual_pct\":null")
                .replace("\"anual_pct\":34.2", "\"anual_pct\":null"));

        new BacktestCommand().execute(cmd("backtest -strategy EmaCross -tf 4h -coins BTCUSDT ETHUSDT"),
                context("10000\n0.02\nn\nn\n"));

        String texto = String.join("\n", out);
        assertTrue(texto.matches("(?s).*Ganancia anual +- +-.*"), texto);
        assertTrue(texto.contains("menos de un año"), texto);
        assertFalse(texto.contains("null"), texto);
    }

    @Test
    @DisplayName("backtest: un exchange o unas fechas mal puestas se rechazan antes de preguntar nada")
    void backtest_rejects_bad_options_before_asking() throws Exception {
        new BacktestCommand().execute(cmd("backtest -strategy EmaCross -tf 4h -coins BTCUSDT -desde 2024-13-01"),
                context(""));
        assertTrue(said("AAAA-MM-DD"));
        CliCommandContext contexto = context("");
        assertThrows(ValidationException.class, () -> new BacktestCommand()
                .execute(cmd("backtest -strategy EmaCross -tf 4h -coins BTCUSDT -exchange kraken"), contexto));
        verify(backtest, never()).ejecutarBacktest(any());
    }

    @Test
    @DisplayName("test: las respuestas fijas del backtest automático son válidas y llega a ejecutarse (#180)")
    void automatic_backtest_answers_are_valid() throws Exception {
        new BacktestCommand().execute(cmd("backtest -strategy EmaCross -tf 4h -coins BTCUSDT"),
                context(TestCommand.BACKTEST_TEST_INPUT));

        verify(backtest).ejecutarBacktest(any());
    }

    @Test
    @DisplayName("test: una línea que no llega a ejecutarse cuenta como fallo (#185)")
    void test_counts_lines_that_did_not_run() throws Exception {
        OptimizeModelUseCase optimize = mock(OptimizeModelUseCase.class);
        when(optimize.optimizarHiperparametros(anyString(), anyString(), anyString(), anyInt(), any(), anyDouble(),
                anyInt(), anyInt())).thenReturn("F1: 55%").thenReturn("Error: No hay datos suficientes");

        new TestCommand().ejecutar(List.of(
                "backtest -strategy EmaCross -tf 4h -coins BTCUSDT",
                "backtest -strategy EmaCross -tf 2h -coins BTCUSDT",
                "backtest -strategy EmaCross -tf 4h",
                "optimize -model xgboost -tf 4h -coins BTCUSDT -d 90",
                "optimize -model xgboost -tf 4h -coins BTCUSDT -d 90",
                "optimize -model xgboost -tf 4h"), CliTestContexts.create("", out::add, 4, session, 8, backtest,
                        11, optimize));

        assertTrue(said("2 exitos, 4 fallos de 6"), String.join("\n", out));
    }

    @Test
    @DisplayName("trade: un timeframe que la app no sabe medir se rechaza antes de preguntar nada (#180)")
    void trade_rejects_unknown_timeframe() throws Exception {
        new TradeCommand().execute(cmd("trade -v -strategy StressTestStrategy -tf 2h -coins BTCUSDT"), context(""));

        assertTrue(said("Timeframe no soportado"));
    }

    @Test
    @DisplayName("start: por id, con -all y con un fallo del servicio")
    void start() throws Exception {
        new StartCommand().execute(cmd("start 7"), context(""));
        verify(lifecycle).iniciarEstrategiaDetenida(7L, 5L);

        new StartCommand().execute(cmd("start -all"), context(""));
        verify(lifecycle).iniciarTodasDetenidas(5L);

        doThrow(new IllegalStateException("ya activa")).when(lifecycle).iniciarEstrategiaDetenida(8L, 5L);
        new StartCommand().execute(cmd("start 8"), context(""));
        assertTrue(said("Error: ya activa"));
    }

    @Test
    @DisplayName("trade -r se rechaza: no hay exchange conectado")
    void trade_real_is_rejected() throws Exception {
        new TradeCommand().execute(cmd("trade -r -strategy EmaCross -tf 1h -coins BTCUSDT"), context(""));

        assertTrue(said("no está disponible"));
        verify(lifecycle, never()).iniciarTradeRT(any(), any(), any(), any(), anyBoolean(), any(), any(), any(), any(),
                any());
    }
}
