package com.bottrading.shared.domain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.bottrading.shared.exceptions.ValidationException;

class ExchangeSimuladoTest {

    @ParameterizedTest
    @CsvSource({
        "bit2me, BIT2ME, 0.006",
        "bitvavo, BITVAVO, 0.0025",
        "binance, BINANCE, 0.001",
        "BitVavo, BITVAVO, 0.0025",
        "BINANCE, BINANCE, 0.001",
    })
    void finds_each_exchange_whatever_the_case(String nombre, ExchangeSimulado esperado, String comision) {
        assertEquals(esperado, ExchangeSimulado.de(nombre));
        assertEquals(0, esperado.comision().compareTo(new java.math.BigDecimal(comision)));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "  "})
    void no_name_means_bit2me(String nombre) {
        assertEquals(ExchangeSimulado.BIT2ME, ExchangeSimulado.de(nombre));
    }

    @Test
    void unknown_name_lists_the_valid_ones() {
        ValidationException error = assertThrows(ValidationException.class, () -> ExchangeSimulado.de("kraken"));
        assertEquals("Exchange desconocido: kraken (usa bit2me, bitvavo, binance)", error.getMessage());
    }
}
