package com.bottrading.trading.infrastructure.bridge;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Component;

import lombok.extern.slf4j.Slf4j;

/**
 * Hasta cuándo ha vigilado el motor cada moneda de cada estrategia. La tabla {@code vigilancia} es lo que se le
 * devuelve al motor al arrancar; la memoria sirve para saber qué monedas llevan demasiado sin datos.
 */
@Slf4j
@Component
public class RegistroVigilancia {

    private static final Duration SIN_DATOS = Duration.ofMinutes(5);
    private static final Duration ENTRE_ESCRITURAS = Duration.ofMinutes(1);
    private static final String GUARDAR =
            "INSERT INTO vigilancia (instancia_id, simbolo, vigilada_hasta) VALUES (?, ?, ?) "
                    + "ON DUPLICATE KEY UPDATE vigilada_hasta = GREATEST(vigilada_hasta, VALUES(vigilada_hasta))";

    private final JdbcTemplate jdbc;
    private final Clock reloj;

    private final Map<Long, Lanzamiento> lanzadas = new ConcurrentHashMap<>();
    private final Map<Clave, Long> ultimaHora = new ConcurrentHashMap<>();
    private final Map<Long, Instant> ultimaEscritura = new ConcurrentHashMap<>();
    private final Map<Long, List<String>> sinExternos = new ConcurrentHashMap<>();

    private record Lanzamiento(Instant momento, List<String> simbolos) {
    }

    private record Clave(Long instanciaId, String simbolo) {
    }

    @Autowired
    public RegistroVigilancia(JdbcTemplate jdbc) {
        this(jdbc, Clock.systemUTC());
    }

    RegistroVigilancia(JdbcTemplate jdbc, Clock reloj) {
        this.jdbc = jdbc;
        this.reloj = reloj;
    }

    /** Al lanzar la estrategia (no en los reinicios del motor): desde aquí cuenta el margen sin datos. */
    public void iniciar(Long instanciaId, Collection<String> simbolos) {
        sinExternos.remove(instanciaId);
        lanzadas.put(instanciaId, new Lanzamiento(reloj.instant(), List.copyOf(simbolos)));
    }

    /**
     * Lo que dice un latido. A la base va como mucho una vez por minuto y estrategia, todas las monedas en una sola
     * operación: con la base caída, cada intento deja sin leer al motor hasta que vence la espera de conexión.
     */
    public void anotar(Long instanciaId, Map<String, Long> vigiladaHasta) {
        if (vigiladaHasta.isEmpty()) {
            return;
        }
        List<Object[]> filas = new ArrayList<>();
        vigiladaHasta.forEach((simbolo, hora) -> {
            ultimaHora.merge(new Clave(instanciaId, simbolo), hora, Math::max);
            filas.add(new Object[] {instanciaId, simbolo, hora});
        });

        Instant escrita = ultimaEscritura.get(instanciaId);
        if (escrita != null && Duration.between(escrita, reloj.instant()).compareTo(ENTRE_ESCRITURAS) < 0) {
            return;
        }
        ultimaEscritura.put(instanciaId, reloj.instant());
        try {
            jdbc.batchUpdate(GUARDAR, filas);
        } catch (DataAccessException e) {
            avisarFalloAlGuardar(instanciaId, e);
        }
    }

    /** Una señal ya procesada se apunta en el momento, para que un reinicio no la vuelva a revisar. */
    public void anotarSenal(Long instanciaId, String simbolo) {
        long ahora = reloj.millis();
        ultimaHora.merge(new Clave(instanciaId, simbolo), ahora, Math::max);
        try {
            jdbc.update(GUARDAR, instanciaId, simbolo, ahora);
        } catch (DataAccessException e) {
            avisarFalloAlGuardar(instanciaId, e);
        }
    }

    /** Lo que hay en la base. Si no se puede leer, falla: arrancar sin saber desde cuándo revisar sería peor. */
    public Map<String, Long> guardada(Long instanciaId) {
        Map<String, Long> guardada = new HashMap<>();
        RowCallbackHandler fila = rs -> guardada.put(rs.getString("simbolo"), rs.getLong("vigilada_hasta"));
        jdbc.query("SELECT simbolo, vigilada_hasta FROM vigilancia WHERE instancia_id = ?", fila, instanciaId);
        return guardada;
    }

    /** Monedas de las estrategias lanzadas que llevan más de 5 minutos sin datos. */
    public Map<Long, List<String>> sinDatos() {
        Instant limite = reloj.instant().minus(SIN_DATOS);
        Map<Long, List<String>> sinDatos = new HashMap<>();
        lanzadas.forEach((instanciaId, lanzamiento) -> {
            List<String> calladas = new ArrayList<>();
            for (String simbolo : lanzamiento.simbolos()) {
                Long hora = ultimaHora.get(new Clave(instanciaId, simbolo));
                boolean lanzadaHaceRato = lanzamiento.momento().isBefore(limite);
                boolean horaAntigua = hora == null || Instant.ofEpochMilli(hora).isBefore(limite);
                if (lanzadaHaceRato && horaAntigua) {
                    calladas.add(simbolo);
                }
            }
            if (!calladas.isEmpty()) {
                sinDatos.put(instanciaId, calladas);
            }
        });
        return sinDatos;
    }

    /** Las series que el último latido dice no tener al día. Solo en memoria: el siguiente latido lo repite. */
    public void anotarSinExternos(Long instanciaId, List<String> series) {
        if (series.isEmpty()) {
            sinExternos.remove(instanciaId);
        } else {
            sinExternos.put(instanciaId, List.copyOf(series));
        }
    }

    public Map<Long, List<String>> sinExternos() {
        return Map.copyOf(sinExternos);
    }

    /** Al parar la estrategia. La fila se queda en la base para el próximo arranque. */
    public void olvidar(Long instanciaId) {
        lanzadas.remove(instanciaId);
        ultimaHora.keySet().removeIf(clave -> clave.instanciaId().equals(instanciaId));
        ultimaEscritura.remove(instanciaId);
        sinExternos.remove(instanciaId);
    }

    /** No se propaga: el motor tiene que seguir leyendo. Un latido posterior lo vuelve a intentar. */
    private void avisarFalloAlGuardar(Long instanciaId, DataAccessException e) {
        log.warn("No se pudo guardar la hora vigilada de la estrategia {}: {}", instanciaId, e.getMessage());
    }
}
