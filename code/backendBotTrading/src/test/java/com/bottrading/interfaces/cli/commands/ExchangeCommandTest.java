package com.bottrading.interfaces.cli.commands;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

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

    private void ejecutar(Supplier<ExchangePort> conexion) throws Exception {
        new ExchangeCommand(conexion).execute(new String[] {"exchange"},
                CliTestContexts.create("", out::add, 4, session));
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
