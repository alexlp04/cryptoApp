package com.bottrading.interfaces.api;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.bottrading.interfaces.api.ApiViews.Strategy;
import com.bottrading.strategy.application.port.in.StrategyLifecycleUseCase;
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

    @BeforeEach
    void setUp() {
        Wallet w = mock(Wallet.class);
        when(w.getId()).thenReturn(3L);
        when(w.getUsuarioId()).thenReturn(9L);
        when(walletRepo.findById(3L)).thenReturn(Optional.of(w));
    }

    private MockMvc mvc(String controlToken) {
        ApiControlService service = new ApiControlService(lifecycle, wallets, usuarios, walletRepo, queries);
        return MockMvcBuilders.standaloneSetup(new ApiController(queries), new ApiControlController(service))
                .addFilters(new ApiTokenFilter(LECTURA, controlToken)).build();
    }

    private ResultActions enviar(String path, String token, String body) throws Exception {
        return mvc(CONTROL).perform(post("/api/v1" + path).header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private static Strategy vista(String estado) {
        return new Strategy(7L, "BreakoutStrategy", null, estado, "12h", List.of("BTCUSDT"), null, null, null, null, null,
                false, 9L, 3L, 0);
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
        when(lifecycle.iniciarTradeRT(any(), any(), any(), any(), anyBoolean(), any(), any(), any(), any()))
                .thenReturn(7L);
        when(queries.strategy(7L)).thenReturn(Optional.of(vista("ACTIVA")));

        enviar("/strategies", CONTROL, LANZAR.formatted("BreakoutStrategy", "12h", "btcusdt", 3, "0.02"))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.id").value(7));

        verify(lifecycle).iniciarTradeRT(eq("BreakoutStrategy"), isNull(), eq("12h"), eq(List.of("BTCUSDT")), eq(false),
                eq(3L), eq(new BigDecimal("0.02")), eq(new BigDecimal("1000")), eq(9L));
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
    @DisplayName("No hay forma de terminar (liquidar) ni de borrar por la API")
    void terminating_is_not_exposed() throws Exception {
        enviar("/strategies/7/term", CONTROL, "").andExpect(status().isNotFound());
        verify(lifecycle, never()).terminarEstrategia(any());
    }
}
