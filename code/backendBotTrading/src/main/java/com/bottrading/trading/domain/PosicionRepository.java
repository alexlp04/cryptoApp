package com.bottrading.trading.domain;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import com.bottrading.strategy.domain.InstanciaEstrategia;

@Repository
public interface PosicionRepository extends JpaRepository<Posicion, Long> {

    Optional<Posicion> findByInstanciaAndSimboloAndAbiertaTrue(InstanciaEstrategia instancia, String simbolo);

    boolean existsByInstanciaAndSimboloAndAbiertaTrue(InstanciaEstrategia instancia, String simbolo);

    /** La última salida por stop u objetivo de una moneda, si la hubo. */
    default Optional<Posicion> ultimaSalidaProtectora(InstanciaEstrategia instancia, String simbolo) {
        return findFirstByInstanciaAndSimboloAndAbiertaFalseAndMotivoCierreInOrderByFechaCierreDesc(instancia, simbolo,
                Arrays.stream(MotivoCierre.values()).filter(MotivoCierre::esProtector).toList());
    }

    Optional<Posicion> findFirstByInstanciaAndSimboloAndAbiertaFalseAndMotivoCierreInOrderByFechaCierreDesc(
            InstanciaEstrategia instancia, String simbolo, List<MotivoCierre> motivos);

    List<Posicion> findByInstanciaAndAbiertaTrue(InstanciaEstrategia instancia);

    List<Posicion> findByInstanciaEsRealTrueAndAbiertaTrue();

    /** Posiciones de una estrategia, abiertas o cerradas, de la más reciente a la más antigua. */
    List<Posicion> findByInstanciaIdAndAbiertaOrderByIdDesc(Long instanciaId, boolean abierta,
            org.springframework.data.domain.Pageable page);

    long countByInstanciaIdAndAbiertaTrue(Long instanciaId);

    /** Operaciones cerradas en orden cronológico, para la curva de resultados. */
    List<Posicion> findByInstanciaIdAndAbiertaFalseOrderByFechaCierreAsc(Long instanciaId);
}
