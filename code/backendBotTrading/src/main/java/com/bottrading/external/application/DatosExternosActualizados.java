package com.bottrading.external.application;

import java.time.LocalDate;

/** Hay valores nuevos guardados, con fecha {@code desde} o posterior. */
public record DatosExternosActualizados(LocalDate desde) {
}
