package com.bottrading.interfaces.cli.commands;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.bottrading.interfaces.cli.CliCommandContext;
import com.bottrading.shared.domain.ExchangeSimulado;
import com.bottrading.shared.exceptions.ValidationException;
import com.bottrading.strategy.application.port.in.StrategyCatalogUseCase;
import com.bottrading.strategy.application.port.in.StrategyLifecycleUseCase;
import com.bottrading.user.domain.Usuario;
import com.bottrading.user.infrastructure.SessionManager;
import com.bottrading.wallet.application.port.in.WalletManagementUseCase;

/** El comando que compromete capital: qué lanza exactamente y cuándo no lanza nada. */
class TradeCommandTest {

    private static final String TRADE = "trade -v -strategy BreakoutStrategy -tf 12h -coins BTCUSDT ETHUSDT";

    private final List<String> out = new ArrayList<>();
    private final SessionManager session = mock(SessionManager.class);
    private final StrategyLifecycleUseCase lifecycle = mock(StrategyLifecycleUseCase.class);
    private final StrategyCatalogUseCase catalog = mock(StrategyCatalogUseCase.class);
    private final WalletManagementUseCase wallets = mock(WalletManagementUseCase.class);

    /** Wallet con 1000 de saldo y 300 ya comprometidos: disponible, 700. */
    @BeforeEach
    void sesionYWallet() {
        when(session.isLoggedIn()).thenReturn(true);
        Usuario usuario = mock(Usuario.class);
        when(usuario.getId()).thenReturn(5L);
        when(session.getCurrentUser()).thenReturn(usuario);
        when(wallets.getBalance("principal")).thenReturn(new BigDecimal("1000"));
        when(wallets.obtenerIdPorNombre("principal")).thenReturn(9L);
        when(catalog.getCapitalComprometido(9L)).thenReturn(new BigDecimal("300"));
    }

    /** Las respuestas por defecto son válidas: si una comprobación faltara, el bot se llegaría a lanzar. */
    private void ejecutar(String linea, String capital, String riesgo) throws Exception {
        String respuestas = "principal\n" + capital + "\n" + riesgo + "\n";
        CliCommandContext context = CliTestContexts.create(respuestas, out::add,
                4, session, 5, lifecycle, 7, catalog, 9, wallets);
        new TradeCommand().execute(linea.split(" "), context);
    }

    private boolean said(String fragment) {
        return out.stream().anyMatch(l -> l.contains(fragment));
    }

    @Test
    @DisplayName("trade -v: lanza con lo que el usuario ha escrito, y puede usar todo lo disponible")
    void lanza_con_los_valores_exactos() throws Exception {
        ejecutar(TRADE + " -exchange bitvavo", "700", "0.02");

        verify(lifecycle).iniciarTradeRT("BreakoutStrategy", null, "12h", List.of("BTCUSDT", "ETHUSDT"), false, 9L,
                new BigDecimal("0.02"), new BigDecimal("700"), 5L, ExchangeSimulado.BITVAVO);
    }

    @Test
    @DisplayName("capital mayor que el total menos lo comprometido: no lanza")
    void capital_mayor_que_el_disponible() {
        IllegalArgumentException error =
                assertThrows(IllegalArgumentException.class, () -> ejecutar(TRADE, "700.01", "0.02"));

        assertTrue(error.getMessage().contains("Saldo insuficiente"));
        verifyNoInteractions(lifecycle);
    }

    @Test
    @DisplayName("estrategia inexistente: no lanza")
    void estrategia_inexistente() throws Exception {
        ejecutar("trade -v -strategy NoExisteStrategy -tf 12h -coins BTCUSDT", "100", "0.02");

        verifyNoInteractions(lifecycle);
        assertTrue(said("NoExisteStrategy"));
    }

    @Test
    @DisplayName("modelo inexistente: no lanza y el mensaje lo nombra")
    void modelo_inexistente() throws Exception {
        ejecutar(TRADE + " -model modelo_que_no_existe", "100", "0.02");

        verifyNoInteractions(lifecycle);
        assertTrue(said("modelo_que_no_existe"));
    }

    @Test
    @DisplayName("-model sin -strategy: no lanza")
    void modelo_sin_estrategia() throws Exception {
        ejecutar("trade -v -model un_modelo -tf 12h -coins BTCUSDT", "100", "0.02");

        verifyNoInteractions(lifecycle);
        assertTrue(said("requiere tambien -strategy"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "0.11"})
    @DisplayName("riesgo fuera de (0, 0.10]: no lanza")
    void riesgo_fuera_de_rango(String riesgo) throws Exception {
        ejecutar(TRADE, "100", riesgo);

        verifyNoInteractions(lifecycle);
        assertTrue(said("El riesgo debe estar entre"));
    }

    @Test
    @DisplayName("exchange desconocido: falla antes de preguntar nada y no lanza")
    void exchange_desconocido() {
        ValidationException error = assertThrows(ValidationException.class,
                () -> ejecutar(TRADE + " -exchange kraken", "100", "0.02"));

        assertTrue(error.getMessage().contains("kraken"));
        assertEquals(List.of(), out);
        verifyNoInteractions(wallets, lifecycle);
    }

    @Test
    @DisplayName("sin sesión: no lanza")
    void sin_sesion() throws Exception {
        when(session.isLoggedIn()).thenReturn(false);

        ejecutar(TRADE, "100", "0.02");

        verifyNoInteractions(wallets, lifecycle);
        assertTrue(said("Debes hacer 'login'"));
    }
}
