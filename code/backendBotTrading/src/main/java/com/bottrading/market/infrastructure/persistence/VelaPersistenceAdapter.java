package com.bottrading.market.infrastructure.persistence;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Component;

import com.bottrading.market.application.port.out.VelaRepositoryPort;
import com.bottrading.market.domain.Vela;
import com.bottrading.market.domain.VelaRepository;
import com.bottrading.shared.exceptions.DataFetchException;

import lombok.RequiredArgsConstructor;

@Component
@RequiredArgsConstructor
public class VelaPersistenceAdapter implements VelaRepositoryPort {

    /** El driver de MySQL guarda en memoria el resultado entero de una consulta: se lee por páginas. */
    private static final int FILAS_POR_PAGINA = 50_000;

    private final VelaRepository velaRepository;
    private final JdbcTemplate jdbc;

    @Override
    public ColumnasDeVelas cargarColumnas(String symbol, String interval) {
        int total = Math.toIntExact(jdbc.queryForObject(
                "SELECT COUNT(*) FROM vela WHERE symbol = ? AND time_interval = ?", Long.class, symbol, interval));
        ColumnasDeVelas columnas = new ColumnasDeVelas(new long[total], new double[total], new double[total],
                new double[total], new double[total], new double[total]);
        int leidas = 0;
        long ultima = Long.MIN_VALUE;
        while (leidas < total) {
            int antes = leidas;
            leidas = leerPagina(columnas, leidas, symbol, interval, ultima);
            if (leidas == antes) {
                break; // se han borrado velas mientras se leía
            }
            ultima = columnas.timestamp()[leidas - 1];
        }
        return leidas == total ? columnas : recortar(columnas, leidas);
    }

    /** Copia en las columnas, a partir de la posición dada, la página posterior a 'ultima'. Devuelve la siguiente. */
    private int leerPagina(ColumnasDeVelas columnas, int posicion, String symbol, String interval, long ultima) {
        int[] i = { posicion };
        jdbc.query("SELECT open_time, open, high, low, close, volume FROM vela "
                + "WHERE symbol = ? AND time_interval = ? AND open_time > ? ORDER BY open_time LIMIT ?",
                (RowCallbackHandler) fila -> {
                    int n = i[0]++;
                    columnas.timestamp()[n] = fila.getLong(1);
                    columnas.open()[n] = obligatorio(fila, 2, symbol);
                    columnas.high()[n] = obligatorio(fila, 3, symbol);
                    columnas.low()[n] = obligatorio(fila, 4, symbol);
                    columnas.close()[n] = obligatorio(fila, 5, symbol);
                    columnas.volume()[n] = obligatorio(fila, 6, symbol);
                }, symbol, interval, ultima, Math.min(FILAS_POR_PAGINA, columnas.timestamp().length - posicion));
        return i[0];
    }

    /** Una vela sin precio o sin volumen es un dato corrupto: getDouble daría 0 sin avisar. */
    private static double obligatorio(ResultSet fila, int columna, String symbol) throws SQLException {
        double valor = fila.getDouble(columna);
        if (fila.wasNull()) {
            throw new DataFetchException("Hay una vela incompleta de " + symbol + ": repite el 'fetch'");
        }
        return valor;
    }

    private static ColumnasDeVelas recortar(ColumnasDeVelas c, int n) {
        return new ColumnasDeVelas(Arrays.copyOf(c.timestamp(), n), Arrays.copyOf(c.open(), n),
                Arrays.copyOf(c.high(), n), Arrays.copyOf(c.low(), n), Arrays.copyOf(c.close(), n),
                Arrays.copyOf(c.volume(), n));
    }

    @Override
    public List<Vela> findBySymbolAndIntervalOrderByOpenTimeAsc(String symbol, String interval) {
        return velaRepository.findBySymbolAndIntervalOrderByOpenTimeAsc(symbol, interval);
    }

    @Override
    public List<Vela> findBySymbolAndIntervalAndOpenTimeGreaterThanEqualOrderByOpenTimeAsc(
            String symbol,
            String interval,
            Long openTime) {
        return velaRepository.findBySymbolAndIntervalAndOpenTimeGreaterThanEqualOrderByOpenTimeAsc(symbol, interval,
                openTime);
    }

    @Override
    public Optional<Vela> findFirstBySymbolAndIntervalOrderByOpenTimeDesc(String symbol, String interval) {
        return velaRepository.findFirstBySymbolAndIntervalOrderByOpenTimeDesc(symbol, interval);
    }

    @Override
    public Long findMaxOpenTimeBySymbolAndInterval(String symbol, String interval) {
        return velaRepository.findMaxOpenTimeBySymbolAndInterval(symbol, interval);
    }

    @Override
    public Long findMinOpenTimeBySymbolAndInterval(String symbol, String interval) {
        return velaRepository.findMinOpenTimeBySymbolAndInterval(symbol, interval);
    }

    @Override
    public long countBySymbolAndIntervalAndOpenTimeBetween(String symbol, String interval, Long from, Long to) {
        return velaRepository.countBySymbolAndIntervalAndOpenTimeBetween(symbol, interval, from, to);
    }

    @Override
    public Long findMinOpenTimeBySymbolAndIntervalAndOpenTimeBetween(String symbol, String interval, Long from,
            Long to) {
        return velaRepository.findMinOpenTimeBySymbolAndIntervalAndOpenTimeBetween(symbol, interval, from, to);
    }

    @Override
    public Long findMaxOpenTimeBySymbolAndIntervalAndOpenTimeBetween(String symbol, String interval, Long from,
            Long to) {
        return velaRepository.findMaxOpenTimeBySymbolAndIntervalAndOpenTimeBetween(symbol, interval, from, to);
    }

    @Override
    public Long findFirstInternalGapOpenTime(String symbol, String interval, Long from, Long to, Long step) {
        return velaRepository.findFirstInternalGapOpenTime(symbol, interval, from, to, step);
    }

    @Override
    public void deleteBySymbolAndIntervalAndOpenTimeGreaterThanEqual(String symbol, String interval, Long openTime) {
        velaRepository.deleteBySymbolAndIntervalAndOpenTimeGreaterThanEqual(symbol, interval, openTime);
    }

    @Override
    public <S extends Vela> S save(S vela) {
        return velaRepository.save(vela);
    }
}
