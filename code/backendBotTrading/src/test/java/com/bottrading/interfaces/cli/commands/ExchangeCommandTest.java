package com.bottrading.interfaces.cli.commands;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.bottrading.shared.exceptions.ExchangeException;
import com.bottrading.trading.application.port.out.ExchangePort;
import com.bottrading.user.infrastructure.SessionManager;

/** El comando que comprueba las claves del exchange, con un exchange falso: nada de red. */
class ExchangeCommandTest {

    private final List<String> out = new ArrayList<>();
    private final SessionManager session = mock(SessionManager.class);
    private final ExchangePort exchange = mock(ExchangePort.class);

    @BeforeEach
    void exchangeFalso() {
        when(session.isLoggedIn()).thenReturn(true);
        when(exchange.nombre()).thenReturn("falso");
        reglas("BTC", "5", "0.0001");
        reglas("ETH", "6", "0.002");
        reglas("SOL", "7", "0.03");
    }

    private void reglas(String base, String minEuros, String minUnidades) {
        when(exchange.reglas(base)).thenReturn(new ExchangePort.Reglas(new BigDecimal(minUnidades),
                new BigDecimal(minEuros), 8, new BigDecimal("0.01")));
    }

    private boolean hayReales;

    private void ejecutar(Supplier<ExchangePort> conexion) throws Exception {
        new ExchangeCommand(conexion, () -> hayReales).execute(new String[] {"exchange"},
                CliTestContexts.create("", out::add, 4, session));
    }

    private void probar(String tecleado, String... argumentos) throws Exception {
        String[] partes = Stream.concat(Stream.of("exchange", "probar"), Stream.of(argumentos)).toArray(String[]::new);
        new ExchangeCommand(() -> exchange, () -> hayReales).execute(partes,
                CliTestContexts.create(tecleado + "\n", out::add, 4, session));
    }

    /** Lo justo para que se pueda preparar la prueba. */
    private void conDinero() {
        when(exchange.nombre()).thenReturn("Bitvavo");
        when(exchange.precio(anyString())).thenReturn(new BigDecimal("50000"));
        when(exchange.saldos()).thenReturn(Map.of("EUR", new BigDecimal("20")));
    }

    private void sinOrdenes() {
        verify(exchange, never()).comprar(any(), any(), any());
        verify(exchange, never()).vender(any(), any(), any());
        verify(exchange, never()).ponerStop(any(), any(), any(), any());
    }

    private String pantalla() {
        return String.join("\n", out);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "comprar", "si"})
    @DisplayName("sin escribir COMPRAR no se envía ninguna orden")
    void sin_confirmar(String tecleado) throws Exception {
        conDinero();

        probar(tecleado);

        assertTrue(pantalla().contains("BTC") && pantalla().contains("6.50") && pantalla().contains("dinero de verdad"),
                pantalla());
        assertTrue(pantalla().contains("No se ha enviado ninguna orden."), pantalla());
        sinOrdenes();
    }

    @Test
    @DisplayName("con COMPRAR empieza la prueba, con la moneda pedida")
    void confirmado() throws Exception {
        conDinero();
        reglas("ETH", "5", "0.0001");
        when(exchange.comprar(any(), any(), any())).thenThrow(new ExchangeException("rechazada"));

        probar("COMPRAR", "eth");

        verify(exchange).comprar(eq("ETH"), eq(new BigDecimal("6.50")), any());
    }

    @Test
    @DisplayName("con una estrategia real sin terminar no sigue")
    void con_estrategia_real() throws Exception {
        conDinero();
        hayReales = true;

        probar("COMPRAR");

        assertTrue(pantalla().contains("estrategias reales"), pantalla());
        sinOrdenes();
    }

    @ParameterizedTest
    @ValueSource(strings = {"DOGE", "BTC extra"})
    @DisplayName("otra moneda o argumentos de más: error y el uso, sin conectar")
    void moneda_no_valida(String argumentos) throws Exception {
        probar("COMPRAR", argumentos.split(" "));

        assertTrue(pantalla().contains("exchange probar [BTC|ETH|SOL]"), pantalla());
        verifyNoInteractions(exchange);
    }

    @Test
    @DisplayName("enseña los euros libres y los mínimos de BTC, ETH y SOL")
    void saldo_y_minimos() throws Exception {
        when(exchange.saldos()).thenReturn(Map.of("EUR", new BigDecimal("50.25"), "BTC", BigDecimal.ONE));

        ejecutar(() -> exchange);

        assertEquals(List.of(
                "falso: claves correctas, 50.25 EUR libres",
                "  BTC/EUR: orden mínima 5 EUR y 0.0001 BTC",
                "  ETH/EUR: orden mínima 6 EUR y 0.002 ETH",
                "  SOL/EUR: orden mínima 7 EUR y 0.03 SOL"), out);
    }

    @Test
    @DisplayName("sin euros en la cuenta dice 0")
    void sin_euros() throws Exception {
        when(exchange.saldos()).thenReturn(Map.of());

        ejecutar(() -> exchange);

        assertEquals("falso: claves correctas, 0 EUR libres", out.get(0));
    }

    @Test
    @DisplayName("claves rechazadas: el error sale del comando (la CLI lo enseña) y no dice que son correctas")
    void claves_rechazadas() {
        when(exchange.saldos()).thenThrow(new ExchangeException("clave no válida"));

        ExchangeException error = assertThrows(ExchangeException.class, () -> ejecutar(() -> exchange));

        assertEquals("clave no válida", error.getMessage());
        assertEquals(List.of(), out);
    }

    @Test
    @DisplayName("sin sesión no se conecta")
    void sin_sesion() throws Exception {
        when(session.isLoggedIn()).thenReturn(false);
        @SuppressWarnings("unchecked")
        Supplier<ExchangePort> conexion = mock(Supplier.class);

        ejecutar(conexion);

        verifyNoInteractions(conexion);
        assertTrue(out.get(0).contains("Debes hacer 'login'"));
    }
}
