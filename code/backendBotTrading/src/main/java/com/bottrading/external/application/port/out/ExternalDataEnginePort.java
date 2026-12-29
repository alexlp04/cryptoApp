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

    Descarga descargarSeries(LocalDate desde, LocalDate hasta);

    Descarga descargarTitulares();
}
