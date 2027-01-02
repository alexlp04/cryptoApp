package com.bottrading.interfaces.api;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.MediaType;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.bottrading.backtesting.application.port.in.ExecuteBacktestUseCase;
import com.bottrading.backtesting.application.port.in.PeticionBacktest;
import com.bottrading.interfaces.api.ApiControlController.NewFetch;
import com.bottrading.interfaces.api.ApiControlController.NewTraining;
import com.bottrading.interfaces.api.ApiViews.Job;
import com.bottrading.interfaces.api.ApiViews.JobState;
import com.bottrading.interfaces.api.ApiViews.Strategy;
import com.bottrading.shared.domain.ExchangeSimulado;
import com.bottrading.shared.exceptions.DataFetchException;
import com.bottrading.shared.exceptions.EnvironmentConfigException;
import com.bottrading.shared.exceptions.ExchangeException;
import com.bottrading.shared.exceptions.StrategyExecutionException;
import com.bottrading.shared.exceptions.ValidationException;
import com.bottrading.shared.utils.PathConfig;
import com.bottrading.external.application.port.in.ActualizarDatosExternosUseCase;
import com.bottrading.market.application.port.in.FetchMarketDataUseCase;
import com.bottrading.strategy.application.port.in.StrategyCatalogUseCase;
import com.bottrading.strategy.application.port.in.StrategyLifecycleUseCase;
import com.bottrading.training.application.port.in.OptimizeModelUseCase;
import com.bottrading.training.application.port.in.TrainModelUseCase;
import com.bottrading.user.application.port.in.CreateUsuarioUseCase;
import com.bottrading.user.application.port.in.GetUsuarioUseCase;
import com.bottrading.user.domain.Usuario;
import com.bottrading.wallet.application.port.in.WalletManagementUseCase;
import com.bottrading.wallet.domain.Wallet;
import com.bottrading.wallet.infrastructure.persistence.WalletRepository;

@DisplayName("API de control: permisos y operaciones de paper trading")
class ApiControlControllerTest {

    private static final String LECTURA = "lectura-0123456789abcdef0123456789abcdef";
    private static final String CONTROL = "control-0123456789abcdef0123456789abcdef";
    private static final String LANZAR = """
            {"estrategia":"%s","timeframe":"%s","simbolos":["%s"],"walletId":%s,"capital":1000,"riesgo":%s}""";

    private final StrategyLifecycleUseCase lifecycle = mock(StrategyLifecycleUseCase.class);
    private final WalletManagementUseCase wallets = mock(WalletManagementUseCase.class);
    private final GetUsuarioUseCase usuarios = mock(GetUsuarioUseCase.class);
    private final WalletRepository walletRepo = mock(WalletRepository.class);
    private final ApiQueryService queries = mock(ApiQueryService.class);
    private final CreateUsuarioUseCase alta = mock(CreateUsuarioUseCase.class);
    private final FetchMarketDataUseCase fetch = mock(FetchMarketDataUseCase.class);
    private final ExecuteBacktestUseCase backtest = mock(ExecuteBacktestUseCase.class);
    private final TrainModelUseCase training = mock(TrainModelUseCase.class);
    private final OptimizeModelUseCase optimization = mock(OptimizeModelUseCase.class);
    private final ActualizarDatosExternosUseCase externos = mock(ActualizarDatosExternosUseCase.class);
    private final ApiJobService jobs = new ApiJobService(fetch, backtest, training, optimization, externos);

    @BeforeEach
    void setUp() {
        Wallet w = mock(Wallet.class);
        when(w.getId()).thenReturn(3L);
        when(w.getUsuarioId()).thenReturn(9L);
        when(walletRepo.findById(3L)).thenReturn(Optional.of(w));
    }

    private MockMvc mvc(String controlToken) {
        ApiControlService service = new ApiControlService(lifecycle, wallets, usuarios, alta, walletRepo, queries);
        return MockMvcBuilders.standaloneSetup(new ApiController(queries, jobs, mock(StrategyCatalogUseCase.class),
                mock(com.bottrading.external.application.ExternalDataService.class)),
                new ApiControlController(service, jobs))
                .setControllerAdvice(new ApiErrorHandler())
                .addFilters(new ApiTokenFilter(LECTURA, controlToken)).build();
    }

    private ResultActions enviar(String path, String token, String body) throws Exception {
        return mvc(CONTROL).perform(post("/api/v1" + path).header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private static Strategy vista(String estado) {
        return new Strategy(7L, "BreakoutStrategy", null, estado, "12h", List.of("BTCUSDT"), null, null, null, null, null,
                false, 9L, 3L, 0, "bit2me");
    }

    static List<Arguments> fallos() {
        String interno = "Error interno: mira los logs";
        return List.of(
                arguments(new ValidationException("saldo insuficiente"), 400, "saldo insuficiente"),
                arguments(new ValidationException("Ya hay una estrategia igual sin terminar: la 3 (ACTIVA). "
                        + "Termínala o usa otra wallet"), 400, "Ya hay una estrategia igual sin terminar: la 3 (ACTIVA). "
                        + "Termínala o usa otra wallet"),
                arguments(new IllegalArgumentException("Estrategia no encontrada: X"), 400,
                        "Estrategia no encontrada: X"),
                arguments(new DataFetchException("sin precio"), 503, "sin precio"),
                arguments(new ExchangeException("el exchange no contesta"), 503, "el exchange no contesta"),
                arguments(new StrategyExecutionException("No se pudo terminar la estrategia"), 500,
                        "No se pudo terminar la estrategia"),
                arguments(new EnvironmentConfigException("Falta key o secret en /home/pi/exchange.properties"), 500,
                        interno),
                arguments(new EnvironmentConfigException("Falta la clave del exchange"), 500,
                        "Falta la clave del exchange"),
                arguments(new IllegalArgumentException("No existe la estrategia 'X' en: /app/code/strategies"), 400,
                        "Petición no válida"),
                arguments(new StrategyExecutionException("fallo: could not execute statement [insert into wallet]"),
                        500, interno),
                arguments(new IllegalStateException("select * from usuario"), 500, interno));
    }

    @ParameterizedTest
    @MethodSource("fallos")
    @DisplayName("Todo fallo sale como {\"error\": ...}, sin rutas ni SQL")
    void every_failure_is_explained(RuntimeException fallo, int codigo, String texto) throws Exception {
        when(queries.strategy(7L)).thenReturn(Optional.of(vista("ACTIVA")));
        doThrow(fallo).when(lifecycle).terminarEstrategia(7L);

        enviar("/strategies/7/terminate", CONTROL, "").andExpect(status().is(codigo))
                .andExpect(content().json("{\"error\":\"" + texto + "\"}", JsonCompareMode.STRICT));
    }

    @Test
    @DisplayName("JSON roto, ruta que no existe o un id que no es un número: 400 o 404 con nuestro texto, nunca 500")
    void client_mistakes_are_not_server_errors() throws Exception {
        enviar("/strategies", CONTROL, "{roto").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Petición mal formada: revisa el JSON y los parámetros"));
        enviar("/strategies/abc/stop", CONTROL, "").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").exists());
        enviar("/nada", CONTROL, "").andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("La ruta no existe"));
        mvc(CONTROL).perform(get("/api/v1/jobs/99").header("Authorization", "Bearer " + CONTROL))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.error").value("trabajo 99 no encontrado"));
    }

    @Test
    @DisplayName("El token de consulta no puede operar, y el de control también puede consultar")
    void read_token_cannot_write() throws Exception {
        enviar("/strategies/7/stop", LECTURA, "").andExpect(status().isForbidden());
        enviar("/strategies/7/stop", "x", "").andExpect(status().isUnauthorized());
        verifyNoInteractions(lifecycle);

        mvc(CONTROL).perform(get("/api/v1/strategies").header("Authorization", "Bearer " + CONTROL))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("Sin token de control configurado nadie puede operar, tampoco con un token vacío")
    void control_is_disabled_by_default() throws Exception {
        for (String header : new String[] {"Bearer " + LECTURA, "Bearer " + CONTROL, "Bearer ", ""}) {
            mvc("").perform(post("/api/v1/strategies/7/stop").header("Authorization", header))
                    .andExpect(status().is4xxClientError());
        }
        verifyNoInteractions(lifecycle);
    }

    @Test
    @DisplayName("Un token de control corto o igual al de consulta impide arrancar")
    void weak_control_token_refuses_to_start() {
        assertThrows(IllegalStateException.class, () -> new ApiTokenFilter(LECTURA, "corto"));
        assertThrows(IllegalStateException.class, () -> new ApiTokenFilter(LECTURA, LECTURA));
        assertDoesNotThrow(() -> new ApiTokenFilter(LECTURA, null));
    }

    @Test
    @DisplayName("Lanzar: siempre en papel y a nombre del dueño de la wallet")
    void launches_as_the_wallet_owner() throws Exception {
        when(lifecycle.iniciarTradeRT(any(), any(), any(), any(), anyBoolean(), any(), any(), any(), any(), any()))
                .thenReturn(7L);
        when(queries.strategy(7L)).thenReturn(Optional.of(vista("ACTIVA")));

        enviar("/strategies", CONTROL, LANZAR.formatted("BreakoutStrategy", "12h", "btcusdt", 3, "0.02"))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.id").value(7));

        verify(lifecycle).iniciarTradeRT(eq("BreakoutStrategy"), isNull(), eq("12h"), eq(List.of("BTCUSDT")), eq(false),
                eq(3L), eq(new BigDecimal("0.02")), eq(new BigDecimal("1000")), eq(9L),
                eq(ExchangeSimulado.BIT2ME));
    }

    @Test
    @DisplayName("Lanzar con exchange lo pasa a la estrategia, y uno desconocido da 400 con los válidos")
    void launches_with_the_chosen_exchange() throws Exception {
        when(queries.strategy(7L)).thenReturn(Optional.of(vista("ACTIVA")));
        when(lifecycle.iniciarTradeRT(any(), any(), any(), any(), anyBoolean(), any(), any(), any(), any(), any()))
                .thenReturn(7L);
        String pedido = LANZAR.formatted("BreakoutStrategy", "12h", "BTCUSDT", 3, "0.02");

        enviar("/strategies", CONTROL, pedido.replace("}", ",\"exchange\":\"bitvavo\"}"))
                .andExpect(status().isCreated());
        verify(lifecycle).iniciarTradeRT(any(), any(), any(), any(), anyBoolean(), any(), any(), any(), any(),
                eq(ExchangeSimulado.BITVAVO));

        enviar("/strategies", CONTROL, pedido.replace("}", ",\"exchange\":\"kraken\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Exchange desconocido: kraken (usa bit2me, bitvavo, binance)"));
        verify(lifecycle, times(1)).iniciarTradeRT(any(), any(), any(), any(), anyBoolean(), any(), any(), any(), any(),
                any());
    }

    @ParameterizedTest
    @DisplayName("Lanzar con un dato inválido da 400 con el motivo y no toca nada")
    @CsvSource({
        "NoExiste, 12h, BTCUSDT, 3, 0.02, no existe la estrategia",
        "../BaseStrategy, 12h, BTCUSDT, 3, 0.02, no existe la estrategia",
        "BreakoutStrategy, 7h, BTCUSDT, 3, 0.02, timeframe",
        "BreakoutStrategy, 12h, BTC/../X, 3, 0.02, símbolo",
        "BreakoutStrategy, 12h, BTCUSDT, 99, 0.02, wallet 99",
        "BreakoutStrategy, 12h, BTCUSDT, null, 0.02, walletId",
        "BreakoutStrategy, 12h, BTCUSDT, 3, 0.5, riesgo",
        "BreakoutStrategy, 12h, BTCUSDT, 3, null, riesgo",
    })
    void rejects_invalid_launches(String estrategia, String tf, String simbolo, String wallet, String riesgo,
            String motivo) throws Exception {
        enviar("/strategies", CONTROL, LANZAR.formatted(estrategia, tf, simbolo, wallet, riesgo))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error", containsString(motivo)));
        verifyNoInteractions(lifecycle);
    }

    @Test
    @DisplayName("Parar y reanudar devuelven el estado, y una transición imposible se dice")
    void stops_and_starts() throws Exception {
        when(queries.strategy(7L)).thenReturn(Optional.of(vista("DETENIDA")));
        enviar("/strategies/7/stop", CONTROL, "").andExpect(status().isOk())
                .andExpect(jsonPath("$.estado").value("DETENIDA"));
        verify(lifecycle).detenerEstrategia(7L);

        when(queries.strategy(7L)).thenReturn(Optional.of(vista("TERMINADA")));
        enviar("/strategies/7/start", CONTROL, "").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error", containsString("TERMINADA")));

        enviar("/strategies/8/stop", CONTROL, "").andExpect(status().isBadRequest());
        verify(lifecycle, never()).detenerEstrategia(8L);
    }

    @Test
    @DisplayName("Crear wallet: de papel, para el usuario indicado y con saldo positivo")
    void creates_a_paper_wallet() throws Exception {
        Usuario u = mock(Usuario.class);
        when(u.getId()).thenReturn(9L);
        when(usuarios.obtenerPorNombre("alex")).thenReturn(u);
        when(wallets.crearWalletDePapel(9L, "w", new BigDecimal("500"))).thenReturn(4L);

        enviar("/wallets", CONTROL, "{\"usuario\":\"alex\",\"nombre\":\" w \",\"saldo\":500}")
                .andExpect(status().isCreated()).andExpect(jsonPath("$.id").value(4));
        enviar("/wallets", CONTROL, "{\"usuario\":\"alex\",\"nombre\":\"w\",\"saldo\":0}")
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("Terminar liquida la estrategia y devuelve cómo queda")
    void terminates() throws Exception {
        when(queries.strategy(7L)).thenReturn(Optional.of(vista("ACTIVA")), Optional.of(vista("TERMINADA")));
        enviar("/strategies/7/terminate", CONTROL, "").andExpect(status().isOk())
                .andExpect(jsonPath("$.estado").value("TERMINADA"));
        verify(lifecycle).terminarEstrategia(7L);
    }

    @Test
    @DisplayName("Sin precio de Binance, terminar responde 503 con el motivo")
    void terminate_without_price_is_unavailable() throws Exception {
        when(queries.strategy(7L)).thenReturn(Optional.of(vista("ACTIVA")));
        org.mockito.Mockito.doThrow(new com.bottrading.shared.exceptions.DataFetchException("sin precio"))
                .when(lifecycle).terminarEstrategia(7L);

        enviar("/strategies/7/terminate", CONTROL, "").andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error").value("sin precio"));
    }

    @Test
    @DisplayName("Crear un usuario exige una contraseña larga y no la devuelve")
    void creates_user() throws Exception {
        Usuario u = mock(Usuario.class);
        when(u.getId()).thenReturn(4L);
        when(alta.registrar("ana", "una-clave-larga")).thenReturn(u);
        enviar("/users", CONTROL, """
                {"nombre":"ana","password":"una-clave-larga"}""").andExpect(status().isCreated())
                .andExpect(content().json("{\"id\":4}", JsonCompareMode.STRICT));
        enviar("/users", CONTROL, """
                {"nombre":"ana","password":"corta"}""").andExpect(status().isBadRequest());
        enviar("/users", LECTURA, "{}").andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("Un backtest se encola, responde al momento y deja su resultado consultable con el token de lectura")
    void runs_a_job() throws Exception {
        when(backtest.ejecutarBacktest(any()))
                .thenReturn("{\"total_trades\":3}");
        enviar("/jobs/backtest", CONTROL, """
                {"estrategia":"BreakoutStrategy","timeframe":"12h","simbolos":["btcusdt"],"riesgo":0.02}""")
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.id").value(1));
        Job job = esperar(1);
        assertEquals(JobState.TERMINADO, job.estado());
        verify(backtest).ejecutarBacktest(new PeticionBacktest("BreakoutStrategy", null, "12h", List.of("BTCUSDT"),
                new BigDecimal("10000"), new BigDecimal("0.02"), ExchangeSimulado.BIT2ME, null, null, false, false));
        mvc(CONTROL).perform(get("/api/v1/jobs/1").header("Authorization", "Bearer " + LECTURA))
                .andExpect(jsonPath("$.resultado").value("{\"total_trades\":3}"));
    }

    @Test
    @DisplayName("Un trabajo que falla explica el motivo y no para la cola")
    void a_failed_job_does_not_stop_the_queue() throws Exception {
        when(training.entrenarModelo(any(), any(), any(), anyInt(), any(), any()))
                .thenThrow(new IllegalStateException("sin memoria")).thenReturn("Error: No hay datos").thenReturn("{}");
        NewTraining t = new NewTraining("xgboost", "BreakoutStrategy", "1h", "BTCUSDT", null, null);
        for (int i = 0; i < 3; i++) {
            jobs.entrenar(t);
        }
        assertEquals(JobState.TERMINADO, esperar(3).estado());
        assertEquals("sin memoria", jobs.trabajo(1L).orElseThrow().resultado());
        assertEquals(JobState.FALLIDO, jobs.trabajo(2L).orElseThrow().estado());
        verify(training, times(3)).entrenarModelo("xgboost", "1h", "BTCUSDT", 365, Map.of(), "BreakoutStrategy");
    }

    @Test
    @DisplayName("Un Error (no una excepción) también deja el trabajo fallido, sin parar la cola (#185)")
    void an_error_fails_the_job() throws Exception {
        when(training.entrenarModelo(any(), any(), any(), anyInt(), any(), any()))
                .thenThrow(new StackOverflowError()).thenReturn("{}");
        NewTraining t = new NewTraining("xgboost", "BreakoutStrategy", "1h", "BTCUSDT", null, null);
        jobs.entrenar(t);
        jobs.entrenar(t);

        assertEquals(JobState.TERMINADO, esperar(2).estado());
        assertEquals(JobState.FALLIDO, jobs.trabajo(1L).orElseThrow().estado());
        assertEquals("Error interno: mira los logs", jobs.trabajo(1L).orElseThrow().resultado());
    }

    @Test
    @DisplayName("El motivo de un trabajo fallido no lleva rutas, SQL ni trazas (#185)")
    void a_failed_job_hides_internal_details() throws Exception {
        when(training.entrenarModelo(any(), any(), any(), anyInt(), any(), any()))
                .thenThrow(new IllegalStateException("No se pudo abrir /home/pi/models/xgb.joblib"))
                .thenThrow(new IllegalStateException("could not execute: insert into vela (symbol) values (?)"))
                .thenReturn("Error: org.hibernate.exception.GenericJDBCException");
        NewTraining t = new NewTraining("xgboost", "BreakoutStrategy", "1h", "BTCUSDT", null, null);
        for (int i = 0; i < 3; i++) {
            jobs.entrenar(t);
        }

        esperar(3);
        for (long id = 1; id <= 3; id++) {
            assertEquals("Error interno: mira los logs", jobs.trabajo(id).orElseThrow().resultado(), "trabajo " + id);
        }
    }

    @Test
    @DisplayName("Cancelar interrumpe el trabajo en marcha, y la cola tiene un máximo")
    void cancels_and_limits() throws Exception {
        CountDownLatch interrumpido = new CountDownLatch(1);
        CountDownLatch empezado = new CountDownLatch(1);
        when(fetch.fetchIncremental(any(), any(), anyInt(), anyLong())).thenAnswer(x -> {
            empezado.countDown();
            try {
                Thread.sleep(60_000);
            } catch (InterruptedException e) {
                interrumpido.countDown();
                throw new IllegalStateException("interrumpido", e);
            }
            return 0L;
        });
        NewFetch f = new NewFetch(List.of("BTCUSDT"), "1h", 30);
        for (int i = 0; i < ApiJobService.MAX_PENDING; i++) {
            jobs.descargar(f);
        }
        assertThrows(ValidationException.class, () -> jobs.descargar(f));
        assertTrue(empezado.await(5, TimeUnit.SECONDS));
        for (long id = ApiJobService.MAX_PENDING; id > 1; id--) {
            jobs.cancelar(id);
        }
        for (int i = 0; i < ApiJobService.MAX_HISTORY; i++) {
            jobs.cancelar(jobs.descargar(f).id());
        }
        assertEquals(ApiJobService.MAX_HISTORY, jobs.trabajos().size());
        assertEquals(JobState.EN_MARCHA, jobs.trabajo(1L).orElseThrow().estado());
        enviar("/jobs/1/cancel", CONTROL, "").andExpect(status().isOk())
                .andExpect(jsonPath("$.estado").value("CANCELADO"));
        assertTrue(interrumpido.await(5, TimeUnit.SECONDS));
        assertEquals(JobState.CANCELADO, jobs.trabajo(1L).orElseThrow().estado());
        verify(fetch, times(1)).fetchIncremental(any(), any(), anyInt(), anyLong());
    }

    @Test
    @DisplayName("El trabajo de velas pone al día los datos externos una vez y cuenta lo que falló (#192)")
    void candles_job_updates_external_data() throws Exception {
        when(externos.ponerAlDia()).thenReturn(Map.of("fred", "HTTP 500"));

        jobs.descargar(new NewFetch(List.of("BTCUSDT", "ETHUSDT"), "1h", 30));
        esperar(1);

        assertEquals(JobState.TERMINADO, jobs.trabajo(1L).orElseThrow().estado());
        assertEquals("Velas al día: [BTCUSDT, ETHUSDT] en 1h. Datos externos sin actualizar: fred: HTTP 500",
                jobs.trabajo(1L).orElseThrow().resultado());
        verify(externos, times(1)).ponerAlDia();
    }

    @Test
    @DisplayName("El exchange y las fechas llegan al caso de uso; nulos son bit2me y sin límite")
    void passes_exchange_and_dates_to_the_backtest() throws Exception {
        when(backtest.ejecutarBacktest(any())).thenReturn("{\"cartera\":{\"anual_pct\":null}}");
        enviar("/jobs/backtest", CONTROL, """
                {"estrategia":"BreakoutStrategy","timeframe":"12h","simbolos":["BTCUSDT"],"riesgo":0.02,
                 "exchange":"bitvavo","desde":"2023-01-01","hasta":"2024-12-31"}""").andExpect(status().isAccepted());
        esperar(1);
        verify(backtest).ejecutarBacktest(new PeticionBacktest("BreakoutStrategy", null, "12h", List.of("BTCUSDT"),
                new BigDecimal("10000"), new BigDecimal("0.02"), ExchangeSimulado.BITVAVO, LocalDate.of(2023, 1, 1),
                LocalDate.of(2024, 12, 31), false, false));
        mvc(CONTROL).perform(get("/api/v1/jobs/1").header("Authorization", "Bearer " + LECTURA))
                .andExpect(jsonPath("$.resultado").value("{\"cartera\":{\"anual_pct\":null}}"));

        enviar("/jobs/backtest", CONTROL, """
                {"estrategia":"BreakoutStrategy","timeframe":"12h","simbolos":["BTCUSDT"],"riesgo":0.02,
                 "exchange":null,"desde":null,"hasta":null}""").andExpect(status().isAccepted());
        esperar(2);
        verify(backtest).ejecutarBacktest(new PeticionBacktest("BreakoutStrategy", null, "12h", List.of("BTCUSDT"),
                new BigDecimal("10000"), new BigDecimal("0.02"), ExchangeSimulado.BIT2ME, null, null, false, false));
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource(delimiter = '|', textBlock = """
            fetch    | {"simbolos":["BTCUSDT"],"timeframe":"1h","dias":99999}
            fetch    | {"simbolos":["../x"],"timeframe":"1h"}
            backtest | {"estrategia":"NoExiste","timeframe":"1h","simbolos":["BTCUSDT"],"riesgo":0.02}
            backtest | {"estrategia":"BreakoutStrategy","timeframe":"1h","simbolos":["BTCUSDT"],"riesgo":0.5}
            backtest | {"estrategia":"BreakoutStrategy","timeframe":"1h","simbolos":["BTCUSDT"],"riesgo":0.02,"desde":"01/01/2023"}
            backtest | {"estrategia":"BreakoutStrategy","timeframe":"1h","simbolos":["BTCUSDT"],"riesgo":0.02,"hasta":"2023-02-30"}
            backtest | {"estrategia":"BreakoutStrategy","timeframe":"1h","simbolos":["BTCUSDT"],"riesgo":0.02,"desde":"2024-01-02","hasta":"2024-01-01"}
            backtest | {"estrategia":"BreakoutStrategy","timeframe":"1h","simbolos":["BTCUSDT"],"riesgo":0.02,"exchange":"kraken"}
            train    | {"modelo":"../x","estrategia":"BreakoutStrategy","timeframe":"1h","simbolo":"BTCUSDT"}
            train    | {"modelo":"svm","estrategia":"BreakoutStrategy","timeframe":"1h"}
            optimize | {"modelo":"svm","estrategia":"BreakoutStrategy","timeframe":"1h","simbolo":"BTCUSDT","pruebas":0}
            optimize | {"modelo":"logistic_regression","estrategia":"BreakoutStrategy","timeframe":"1h","simbolo":"BTCUSDT"}
            """)
    @DisplayName("Un trabajo con datos inválidos se rechaza sin encolarlo")
    void rejects_invalid_jobs(String tipo, String body) throws Exception {
        enviar("/jobs/" + tipo, CONTROL, body).andExpect(status().isBadRequest());
        assertTrue(jobs.trabajos().isEmpty());
    }

    @ParameterizedTest
    @CsvSource({"/strategies, ',\"walletId\":3,\"capital\":1000'", "/jobs/backtest, ''"})
    @DisplayName("Lanzar o probar con un modelo ajeno da 400 y no reserva ni encola nada (#194)")
    void a_foreign_model_is_rejected(String ruta, String extra) throws Exception {
        String ajeno = "El modelo 'mio' se entrenó para ETHUSDT en 1h con BreakoutStrategy.";
        try (var modelos = mockStatic(PathConfig.class, CALLS_REAL_METHODS)) {
            modelos.when(() -> PathConfig.motivoParaNoUsarModelo("mio", "BreakoutStrategy", "12h", "BTCUSDT"))
                    .thenReturn(Optional.of(ajeno));

            enviar(ruta, CONTROL, """
                    {"estrategia":"BreakoutStrategy","modelo":"mio","timeframe":"12h","simbolos":["BTCUSDT"],
                     "riesgo":0.02%s}""".formatted(extra))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value(ajeno));
        }
        verifyNoInteractions(lifecycle);
        assertTrue(jobs.trabajos().isEmpty());
    }

    private Job esperar(long id) throws InterruptedException {
        for (int i = 0; i < 500 && !jobs.trabajo(id).orElseThrow().estado().fin(); i++) {
            Thread.sleep(10);
        }
        return jobs.trabajo(id).orElseThrow();
    }

    @Test
    @DisplayName("Lanzar con una serie inventada da 400 y no reserva fondos (#192)")
    void serie_inventada_da_400_sin_reservar() throws Exception {
        var comprobacion = mock(com.bottrading.strategy.application.port.out.ComprobarDatosExternosPort.class);
        doThrow(new ValidationException("EXTERNAL_DATA con series desconocidas: ['inventada']"))
                .when(comprobacion).comprobar("BreakoutStrategy", List.of("BTCUSDT"));
        var contabilidad = mock(com.bottrading.trading.application.port.in.AccountingUseCase.class);
        var ciclo = new com.bottrading.strategy.application.StrategyLifecycleApplicationService(
                mock(com.bottrading.strategy.application.port.out.InstanciaEstrategiaRepositoryPort.class),
                contabilidad, mock(com.bottrading.trading.application.port.in.ProcessSignalUseCase.class),
                mock(com.bottrading.trading.infrastructure.bridge.StrategyRuntimeCoordinator.class),
                mock(com.bottrading.trading.application.port.in.RealModeUseCase.class),
                mock(org.springframework.transaction.support.TransactionTemplate.class), comprobacion);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new ApiControlController(
                new ApiControlService(ciclo, wallets, usuarios, alta, walletRepo, queries), jobs))
                .setControllerAdvice(new ApiErrorHandler())
                .addFilters(new ApiTokenFilter(LECTURA, CONTROL)).build();

        mvc.perform(post("/api/v1/strategies").header("Authorization", "Bearer " + CONTROL)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(LANZAR.formatted("BreakoutStrategy", "12h", "BTCUSDT", "3", "0.01")))
                .andExpect(status().isBadRequest())
                .andExpect(content().string(containsString("inventada")));

        verifyNoInteractions(contabilidad);
    }
}
