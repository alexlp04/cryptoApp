package com.bottrading.external.application.port.out;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/** Lo que descarga el motor de datos externos. Si el motor entero falla, lanza. */
public interface ExternalDataEnginePort {

    record Valor(String nombre, String moneda, LocalDate fecha, double valor) {
    }

    record Titular(String fuente, String idOrigen, long publicado, String texto, int respuestas) {
    }

    /** {@code errores}: motivo de cada fuente que falló; lo demás vale. */
    record Descarga(List<Valor> valores, List<Titular> titulares, Map<String, String> errores) {
    }

    /**
     * @param ultimas nombre, moneda ({@code ""} en las series comunes) y último día guardado; cada una se pide desde
     *                unos días antes, y entera la que no esté
     */
    Descarga descargarSeries(Map<String, Map<String, LocalDate>> ultimas, LocalDate hasta);

    Descarga descargarTitulares();
}
