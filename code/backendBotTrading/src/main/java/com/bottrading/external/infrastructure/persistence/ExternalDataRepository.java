package com.bottrading.external.infrastructure.persistence;

import java.sql.Date;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import com.bottrading.external.application.TablaExterna;
import com.bottrading.external.application.port.out.ExternalDataEnginePort.Titular;
import com.bottrading.external.application.port.out.ExternalDataEnginePort.Valor;

import lombok.RequiredArgsConstructor;

/** Tablas {@code dato_externo} y {@code titular}. Nunca se modifica ni se borra una fila. */
@Repository
@RequiredArgsConstructor
public class ExternalDataRepository {

    private static final int LOTE = 1000;
    private static final int LARGO_TEXTO = 500;
    /** Diferencia relativa por debajo de la cual dos valores son el mismo (ruido del redondeo). */
    private static final double TOLERANCIA = 1e-12;

    private final JdbcTemplate jdbc;

    public record ResumenSerie(String nombre, LocalDate ultimaFecha, double ultimoValor, int monedas,
            Instant vistoEn) {
    }

    public record ResumenTitulares(String fuente, long guardados, Instant ultimoPublicado) {
    }

    private record Clave(String nombre, String moneda, LocalDate fecha) {
    }

    /** El último día guardado de cada serie y moneda: nombre, moneda ({@code ""} en las comunes) y fecha. */
    public Map<String, Map<String, LocalDate>> ultimasFechas() {
        Map<String, Map<String, LocalDate>> ultimas = new HashMap<>();
        RowCallbackHandler fila = rs -> ultimas.computeIfAbsent(rs.getString("nombre"), nombre -> new HashMap<>())
                .put(rs.getString("moneda"), rs.getDate("ultima").toLocalDate());
        jdbc.query("SELECT nombre, moneda, MAX(fecha) AS ultima FROM dato_externo GROUP BY nombre, moneda", fila);
        return ultimas;
    }

    /**
     * Todas las versiones de las series comunes y de las monedas de los símbolos pedidos.
     *
     * @param desde primer día que interesa; {@code null} para todo el histórico
     */
    public TablaExterna leer(Collection<String> simbolos, LocalDate desde) {
        TablaExterna tabla = new TablaExterna(new ArrayList<>(), new ArrayList<>(), new ArrayList<>(),
                new ArrayList<>(), new ArrayList<>());
        RowCallbackHandler fila = rs -> {
            String moneda = rs.getString("moneda");
            if (!moneda.isEmpty() && simbolos.stream().noneMatch(s -> s.startsWith(moneda))) {
                return;
            }
            tabla.nombre().add(rs.getString("nombre"));
            tabla.moneda().add(moneda);
            tabla.fecha().add(rs.getDate("fecha").toLocalDate().toString());
            tabla.valor().add(rs.getDouble("valor"));
            tabla.vistoEn().add(rs.getLong("visto_en"));
        };
        jdbc.query("SELECT nombre, moneda, fecha, valor, visto_en FROM dato_externo WHERE fecha >= ?", fila,
                Date.valueOf(desde == null ? LocalDate.EPOCH : desde));
        return tabla;
    }

    /** Añade los valores que no se conocían o que han cambiado. Devuelve cuántos. */
    @Transactional
    public int guardarValores(List<Valor> valores, long vistoEn) {
        if (valores.isEmpty()) {
            return 0;
        }
        Map<Clave, Double> recibidos = new LinkedHashMap<>();
        valores.forEach(v -> recibidos.put(new Clave(v.nombre(), v.moneda(), v.fecha()), v.valor()));
        Map<Clave, Double> guardados = ultimasVersiones(recibidos.keySet());

        List<Map.Entry<Clave, Double>> nuevos = recibidos.entrySet().stream()
                .filter(e -> !esElMismo(guardados.get(e.getKey()), e.getValue()))
                .toList();
        jdbc.batchUpdate("INSERT INTO dato_externo (nombre, moneda, fecha, valor, visto_en) VALUES (?, ?, ?, ?, ?)",
                nuevos, LOTE, (ps, e) -> {
                    ps.setString(1, e.getKey().nombre());
                    ps.setString(2, e.getKey().moneda());
                    ps.setDate(3, Date.valueOf(e.getKey().fecha()));
                    ps.setDouble(4, e.getValue());
                    ps.setLong(5, vistoEn);
                });
        return nuevos.size();
    }

    /** La versión más reciente de todo lo guardado entre las fechas recibidas, en una sola consulta. */
    private Map<Clave, Double> ultimasVersiones(Set<Clave> claves) {
        LocalDate desde = claves.stream().map(Clave::fecha).min(LocalDate::compareTo).orElseThrow();
        LocalDate hasta = claves.stream().map(Clave::fecha).max(LocalDate::compareTo).orElseThrow();
        Map<Clave, Double> versiones = new HashMap<>();
        RowCallbackHandler fila = rs -> versiones.put(
                new Clave(rs.getString("nombre"), rs.getString("moneda"), rs.getDate("fecha").toLocalDate()),
                rs.getDouble("valor"));
        // Ordenadas por visto_en: la última de cada clave pisa a las anteriores.
        jdbc.query("SELECT nombre, moneda, fecha, valor FROM dato_externo WHERE fecha BETWEEN ? AND ? "
                + "ORDER BY visto_en", fila, Date.valueOf(desde), Date.valueOf(hasta));
        return versiones;
    }

    private static boolean esElMismo(Double guardado, double nuevo) {
        if (guardado == null) {
            return false;
        }
        return Math.abs(guardado - nuevo) <= TOLERANCIA * Math.max(Math.abs(guardado), Math.abs(nuevo));
    }

    /** Un titular ya guardado se ignora: se queda lo que se vio la primera vez. */
    @Transactional
    public void guardarTitulares(List<Titular> titulares, long vistoEn) {
        jdbc.batchUpdate("INSERT IGNORE INTO titular (fuente, id_origen, publicado, visto_en, texto, respuestas) "
                + "VALUES (?, ?, ?, ?, ?, ?)", titulares, LOTE, (ps, t) -> {
                    ps.setString(1, t.fuente());
                    ps.setString(2, t.idOrigen());
                    ps.setLong(3, t.publicado());
                    ps.setLong(4, vistoEn);
                    ps.setString(5, recortar(t.texto()));
                    ps.setInt(6, t.respuestas());
                });
    }

    /** Por caracteres y no por {@code char}, para no partir un emoji. */
    private static String recortar(String texto) {
        if (texto.codePointCount(0, texto.length()) <= LARGO_TEXTO) {
            return texto;
        }
        return texto.substring(0, texto.offsetByCodePoints(0, LARGO_TEXTO));
    }

    /** De cada serie, su último día. En el funding, que va por moneda, el valor que se enseña es el de BTC. */
    public List<ResumenSerie> resumenSeries() {
        String porSerie = "SELECT nombre, MAX(fecha) AS ultima, COUNT(DISTINCT NULLIF(moneda, '')) AS monedas "
                + "FROM dato_externo GROUP BY nombre ORDER BY nombre";
        // Se lee entera antes de pedir los valores: así no hacen falta dos conexiones a la vez.
        return jdbc.queryForList(porSerie).stream()
                .map(f -> resumenDe((String) f.get("nombre"), ((Date) f.get("ultima")).toLocalDate(),
                        ((Number) f.get("monedas")).intValue()))
                .toList();
    }

    private ResumenSerie resumenDe(String nombre, LocalDate ultimaFecha, int monedas) {
        String ultimoValor = "SELECT valor, visto_en FROM dato_externo WHERE nombre = ? AND fecha = ? "
                + "ORDER BY CASE WHEN moneda = 'BTC' THEN 0 ELSE 1 END, moneda, visto_en DESC LIMIT 1";
        return jdbc.queryForObject(ultimoValor, (rs, n) -> new ResumenSerie(nombre, ultimaFecha,
                rs.getDouble("valor"), monedas, Instant.ofEpochMilli(rs.getLong("visto_en"))),
                nombre, Date.valueOf(ultimaFecha));
    }

    /** Sin el texto, a propósito. */
    public List<ResumenTitulares> resumenTitulares() {
        return jdbc.query("SELECT fuente, COUNT(*) AS guardados, MAX(publicado) AS ultimo FROM titular "
                + "GROUP BY fuente ORDER BY fuente", (rs, n) -> new ResumenTitulares(rs.getString("fuente"),
                        rs.getLong("guardados"), Instant.ofEpochMilli(rs.getLong("ultimo"))));
    }
}
