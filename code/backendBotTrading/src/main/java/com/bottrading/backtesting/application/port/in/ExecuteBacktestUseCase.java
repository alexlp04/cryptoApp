package com.bottrading.backtesting.application.port.in;

/**
 * Puerto de entrada para ejecución de backtests.
 */
public interface ExecuteBacktestUseCase {

    /** @return el resultado en JSON: la cartera y las estadísticas por moneda (estas se guardan además en CSV). */
    String ejecutarBacktest(PeticionBacktest peticion);
}
