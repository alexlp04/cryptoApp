package com.bottrading.external.application.port.in;

import java.util.Map;

public interface ActualizarDatosExternosUseCase {

    /**
     * Pone al día las series antes de usarlas, aunque la descarga programada esté apagada. No lanza.
     *
     * @return el motivo de cada fuente que falló; vacío si todo está al día
     */
    Map<String, String> ponerAlDia();
}
