package com.bottrading.backtesting.application.port.in;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import com.bottrading.shared.domain.ExchangeSimulado;
import com.bottrading.shared.domain.FechasBacktest;

/**
 * Backtest de cartera: las monedas se prueban juntas, con un solo capital.
 *
 * @param modelo nulo en un backtest clásico
 * @param desde  primer día que se opera (incluido, UTC); nulo, sin límite
 * @param hasta  último día que se opera (incluido, UTC); nulo, sin límite
 */
public record PeticionBacktest(String estrategia, String modelo, String timeframe, List<String> monedas,
        BigDecimal capital, BigDecimal riesgo, ExchangeSimulado exchange, LocalDate desde, LocalDate hasta,
        boolean limpiarPrevios, boolean guardarTrades) {

    public PeticionBacktest {
        FechasBacktest.exigirOrden(desde, hasta);
    }
}
