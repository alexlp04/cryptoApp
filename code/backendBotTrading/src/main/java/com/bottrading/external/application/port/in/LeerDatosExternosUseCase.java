package com.bottrading.external.application.port.in;

import java.time.LocalDate;
import java.util.Collection;

import com.bottrading.external.application.TablaExterna;

public interface LeerDatosExternosUseCase {

    /**
     * Lo guardado para esos símbolos. No espera a una descarga en marcha.
     *
     * @param desde primer día que interesa; {@code null} para todo el histórico
     */
    TablaExterna leer(Collection<String> simbolos, LocalDate desde);
}
