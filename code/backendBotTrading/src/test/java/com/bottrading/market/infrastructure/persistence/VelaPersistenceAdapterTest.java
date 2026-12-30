package com.bottrading.market.infrastructure.persistence;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import com.bottrading.market.application.port.out.VelaRepositoryPort;
import com.bottrading.market.application.port.out.VelaRepositoryPort.ColumnasDeVelas;
import com.bottrading.market.domain.Vela;
import com.bottrading.market.domain.VelaRepository;
import com.bottrading.shared.exceptions.DataFetchException;
import com.bottrading.trading.infrastructure.bridge.protocol.IpcMessagePackCodec;
import com.bottrading.trading.infrastructure.bridge.protocol.IpcMessageType;

@DataJpaTest
@ActiveProfiles("test")
@Import(VelaPersistenceAdapter.class)
class VelaPersistenceAdapterTest {

    private static final String INSERT = "INSERT INTO vela (symbol, time_interval, open_time, open, high, low, close, "
            + "volume, close_time, eliminado) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, FALSE)";

    @Autowired
    private VelaRepositoryPort velas;

    @Autowired
    private VelaRepository entidadesJpa;

    @Autowired
    private JdbcTemplate jdbc;

    private void insertar(String symbol, int cuantas) {
        List<Object[]> filas = new ArrayList<>();
        for (int i = cuantas - 1; i >= 0; i--) { // al revés: el orden lo tiene que poner la consulta
            BigDecimal precio = new BigDecimal("1234567890.12345678").subtract(BigDecimal.valueOf(i));
            filas.add(new Object[] { symbol, "1h", i * 1000L, precio, precio.add(BigDecimal.ONE),
                    precio.subtract(BigDecimal.ONE), precio, new BigDecimal("10000000000.00000001"), i * 1000L + 999 });
        }
        jdbc.batchUpdate(INSERT, filas);
    }

    @Test
    @DisplayName("Las columnas son las de las entidades, en orden y con más de una página (#185)")
    void las_columnas_coinciden_con_las_entidades() {
        insertar("BTCUSDT", 50_003);
        insertar("ETHUSDT", 2);

        ColumnasDeVelas columnas = velas.cargarColumnas("BTCUSDT", "1h");

        List<Vela> entidades = entidadesJpa.findBySymbolAndIntervalOrderByOpenTimeAsc("BTCUSDT", "1h");
        assertArrayEquals(entidades.stream().mapToLong(Vela::getOpenTime).toArray(), columnas.timestamp());
        assertArrayEquals(entidades.stream().mapToDouble(v -> v.getOpen().doubleValue()).toArray(), columnas.open());
        assertArrayEquals(entidades.stream().mapToDouble(v -> v.getHigh().doubleValue()).toArray(), columnas.high());
        assertArrayEquals(entidades.stream().mapToDouble(v -> v.getLow().doubleValue()).toArray(), columnas.low());
        assertArrayEquals(entidades.stream().mapToDouble(v -> v.getClose().doubleValue()).toArray(), columnas.close());
        assertArrayEquals(entidades.stream().mapToDouble(v -> v.getVolume().doubleValue()).toArray(),
                columnas.volume());
        assertEquals(50_003, columnas.timestamp().length);
        assertEquals(0, velas.cargarColumnas("SOLUSDT", "1h").timestamp().length);
    }

    @Test
    @DisplayName("Al motor le llegan las seis listas, y un BigDecimal de 18 cifras no rompe msgpack (#98)")
    void las_columnas_viajan_como_seis_listas() throws IOException {
        insertar("BTCUSDT", 2);
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        IpcMessagePackCodec.writeEnvelope(out, IpcMessageType.BACKTEST_REQUEST, velas.cargarColumnas("BTCUSDT", "1h"));

        Map<?, ?> payload = (Map<?, ?>) IpcMessagePackCodec.readEnvelope(new ByteArrayInputStream(out.toByteArray()))
                .get("payload");
        assertEquals(List.of("timestamp", "open", "high", "low", "close", "volume"), List.copyOf(
                payload.keySet().stream().map(String::valueOf).toList()));
        assertEquals(2, ((List<?>) payload.get("close")).size());
    }

    @Test
    @DisplayName("Una vela sin volumen es un error, no un cero")
    void una_vela_incompleta_es_un_error() {
        jdbc.update(INSERT, "BTCUSDT", "1h", 0L, 1, 1, 1, 1, null, 999L);

        assertThrows(DataFetchException.class, () -> velas.cargarColumnas("BTCUSDT", "1h"));
    }
}
