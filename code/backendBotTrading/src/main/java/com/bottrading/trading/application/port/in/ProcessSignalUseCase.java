package com.bottrading.trading.application.port.in;

import com.bottrading.trading.infrastructure.bridge.SignalDTO;

/**
 * Puerto de entrada para procesamiento de señales de paper trading.
 */
public interface ProcessSignalUseCase {

    void onSignal(Long instanciaId, SignalDTO signal);

    /**
     * Cierra a mercado lo que la estrategia tenga abierto y la termina, devolviendo los fondos a la wallet. Si no se
     * puede saber el precio lanza DataFetchException y no cambia nada: se puede reintentar.
     */
    void liquidar(Long instanciaId);
}
