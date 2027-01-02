package com.bottrading.external.application;

import java.util.List;
import java.util.Map;

/** Las series por columnas, como viajan a los motores: la posición {@code i} de cada lista es una versión de un dato. */
public record TablaExterna(List<String> nombre, List<String> moneda, List<String> fecha, List<Double> valor,
        List<Long> vistoEn) {

    public Map<String, Object> comoPayload() {
        return Map.of("nombre", nombre, "moneda", moneda, "fecha", fecha, "valor", valor, "visto_en", vistoEn);
    }
}
