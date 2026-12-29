package com.bottrading.backtesting.application.port.in;

import java.math.BigDecimal;
import java.util.List;

/**
 * Puerto de entrada para ejecución de backtests.
 */
public interface ExecuteBacktestUseCase {

    /** @return las estadísticas por símbolo, en JSON (también se guardan en CSV). */
    @SuppressWarnings("java:S107")
    String ejecutarBacktest(String nombreEstra, String modelName, String tf, List<String> coins,
                          BigDecimal capitalAsignado, BigDecimal risk,
                          boolean limpiarBacktestsPrevios, boolean guardarTrades);
}
