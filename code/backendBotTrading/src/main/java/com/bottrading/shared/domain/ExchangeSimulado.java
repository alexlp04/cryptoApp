package com.bottrading.shared.domain;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Locale;
import java.util.stream.Collectors;

import com.bottrading.shared.exceptions.ValidationException;

/**
 * Exchange cuya tarifa paga una simulación: la comisión por lado del primer tramo a mercado, en pares con euros.
 * Si un exchange la cambia, se cambia aquí.
 */
public enum ExchangeSimulado {

    BIT2ME("0.006"),
    BITVAVO("0.0025"),
    BINANCE("0.001");

    public static final ExchangeSimulado POR_DEFECTO = BIT2ME;

    private final BigDecimal comision;

    ExchangeSimulado(String comision) {
        this.comision = new BigDecimal(comision);
    }

    public BigDecimal comision() {
        return comision;
    }

    /** Nombre en minúsculas, como se escribe y se enseña. */
    public String nombre() {
        return name().toLowerCase(Locale.ROOT);
    }

    /** Sin distinguir mayúsculas; sin nombre, {@link #POR_DEFECTO}. */
    public static ExchangeSimulado de(String nombre) {
        if (nombre == null || nombre.isBlank()) {
            return POR_DEFECTO;
        }
        return Arrays.stream(values())
                .filter(e -> e.name().equalsIgnoreCase(nombre.trim()))
                .findFirst()
                .orElseThrow(() -> new ValidationException("Exchange desconocido: " + nombre + " (usa "
                        + Arrays.stream(values()).map(ExchangeSimulado::nombre).collect(Collectors.joining(", ")) + ")"));
    }
}
