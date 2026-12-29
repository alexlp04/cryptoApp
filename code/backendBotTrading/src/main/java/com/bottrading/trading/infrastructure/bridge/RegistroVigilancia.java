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

    private final JdbcTemplate jdbc;
    private final Clock reloj;

    private final Map<Long, Lanzamiento> lanzadas = new ConcurrentHashMap<>();
    private final Map<Clave, Long> ultimaHora = new ConcurrentHashMap<>();
    private final Map<Clave, Instant> ultimaEscritura = new ConcurrentHashMap<>();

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
        lanzadas.put(instanciaId, new Lanzamiento(reloj.instant(), List.copyOf(simbolos)));
    }

    /** Lo que dice un latido. A la base va como mucho una vez por minuto y moneda. */
    public void anotar(Long instanciaId, Map<String, Long> vigiladaHasta) {
        vigiladaHasta.forEach((simbolo, hora) -> {
            Clave clave = new Clave(instanciaId, simbolo);
            ultimaHora.merge(clave, hora, Math::max);
            Instant escrita = ultimaEscritura.get(clave);
            if (escrita == null || Duration.between(escrita, reloj.instant()).compareTo(ENTRE_ESCRITURAS) >= 0) {
                guardar(clave, hora);
            }
        });
    }

    /** Una señal ya procesada se apunta en el momento, para que un reinicio no la vuelva a revisar. */
    public void anotarSenal(Long instanciaId, String simbolo) {
        Clave clave = new Clave(instanciaId, simbolo);
        long ahora = reloj.millis();
        ultimaHora.merge(clave, ahora, Math::max);
        guardar(clave, ahora);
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

    /** Al parar la estrategia. La fila se queda en la base para el próximo arranque. */
    public void olvidar(Long instanciaId) {
        lanzadas.remove(instanciaId);
        ultimaHora.keySet().removeIf(clave -> clave.instanciaId().equals(instanciaId));
        ultimaEscritura.keySet().removeIf(clave -> clave.instanciaId().equals(instanciaId));
    }

    private void guardar(Clave clave, long hora) {
        ultimaEscritura.put(clave, reloj.instant());
        try {
            jdbc.update(
                    "INSERT INTO vigilancia (instancia_id, simbolo, vigilada_hasta) VALUES (?, ?, ?) "
                            + "ON DUPLICATE KEY UPDATE vigilada_hasta = GREATEST(vigilada_hasta, VALUES(vigilada_hasta))",
                    clave.instanciaId(), clave.simbolo(), hora);
        } catch (DataAccessException e) {
            // El motor tiene que seguir leyendo: se vuelve a intentar con un latido posterior.
            log.warn("No se pudo guardar la hora vigilada de {} (estrategia {}): {}",
                    clave.simbolo(), clave.instanciaId(), e.getMessage());
        }
    }
}
