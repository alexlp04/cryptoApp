package com.bottrading.shared.domain;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;

import com.bottrading.shared.exceptions.ValidationException;

/** Las fechas de un backtest (-desde y -hasta), con las mismas reglas en la consola y en la API. */
public final class FechasBacktest {

    private FechasBacktest() {
    }

    /** AAAA-MM-DD; sin texto, nulo (sin límite). */
    public static LocalDate leer(String texto) {
        if (texto == null || texto.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(texto.trim());
        } catch (DateTimeParseException e) {
            throw new ValidationException("Fecha no válida: " + texto + " (usa AAAA-MM-DD)");
        }
    }

    public static void exigirOrden(LocalDate desde, LocalDate hasta) {
        if (desde != null && hasta != null && desde.isAfter(hasta)) {
            throw new ValidationException("La fecha inicial (" + desde + ") es posterior a la final (" + hasta + ")");
        }
    }
}
