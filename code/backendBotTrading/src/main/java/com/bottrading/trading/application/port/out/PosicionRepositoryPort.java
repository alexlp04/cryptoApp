package com.bottrading.trading.application.port.out;

import java.util.List;
import java.util.Optional;

import com.bottrading.strategy.domain.InstanciaEstrategia;
import com.bottrading.trading.domain.Posicion;

/**
 * Puerto de salida para persistencia de posiciones de trading.
 */
public interface PosicionRepositoryPort {

    Optional<Posicion> findById(Long id);

    Optional<Posicion> findByInstanciaAndSimboloAndAbiertaTrue(InstanciaEstrategia instancia, String simbolo);

    boolean existsByInstanciaAndSimboloAndAbiertaTrue(InstanciaEstrategia instancia, String simbolo);

    /** La posición cerrada más reciente de esa moneda que salió por stop u objetivo. */
    Optional<Posicion> ultimaSalidaProtectora(InstanciaEstrategia instancia, String simbolo);

    List<Posicion> findByInstanciaAndAbiertaTrue(InstanciaEstrategia instancia);

    List<Posicion> findByInstanciaEsRealTrueAndAbiertaTrue();

    <S extends Posicion> S save(S posicion);
}
