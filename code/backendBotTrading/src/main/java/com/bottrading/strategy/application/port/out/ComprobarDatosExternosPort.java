package com.bottrading.strategy.application.port.out;

import java.util.List;

/** Comprueba, antes de lanzar una estrategia, que los datos externos que declara existen para sus monedas. */
public interface ComprobarDatosExternosPort {

    /**
     * @throws com.bottrading.shared.exceptions.ValidationException si la estrategia pide algo que no existe
     */
    void comprobar(String estrategia, List<String> simbolos);
}
