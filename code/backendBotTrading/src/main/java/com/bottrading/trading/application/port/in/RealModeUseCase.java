package com.bottrading.trading.application.port.in;

import java.math.BigDecimal;
import java.util.List;

/** Comprobaciones del modo real. Todas lanzan ValidationException o ExchangeException si no se puede operar. */
public interface RealModeUseCase {

    /** Alguna estrategia real sin terminar. */
    boolean hayEstrategiasReales();

    /** Antes de crear una estrategia real: modo encendido, tope de euros y pares contra el euro. */
    void validarAlta(BigDecimal capital, List<String> simbolos);

    /** Antes de arrancar (o reanudar) una estrategia: lo que dice la app debe estar en el exchange. Si no es real, nada. */
    void prepararArranque(Long instanciaId);
}
