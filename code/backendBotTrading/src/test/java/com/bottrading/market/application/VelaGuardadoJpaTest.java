package com.bottrading.market.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import com.bottrading.market.application.port.out.VelaRepositoryPort;
import com.bottrading.market.domain.Vela;
import com.bottrading.market.domain.VelaRepository;
import com.bottrading.trading.infrastructure.bridge.PythonBridgeFacade;
import com.google.gson.JsonParser;

/** El INSERT de velas contra el esquema que crean las migraciones de Flyway (perfil 'schema'). */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("schema")
class VelaGuardadoJpaTest {

    private static final long APERTURA = 1_704_067_200_000L; // 2024-01-01 00:00 UTC

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private VelaRepository velas;

    /** Guarda por el camino de fetchRange la vela que devolvería Binance. */
    private void guardar(String symbol, String klines) {
        FetchService service = spy(new FetchService(mock(VelaRepositoryPort.class), jdbc,
                mock(PythonBridgeFacade.class)));
        doReturn(JsonParser.parseString(klines).getAsJsonArray()).when(service)
                .requestKlines(any(), anyString(), anyString(), anyLong(), anyLong());
        LocalDateTime apertura = LocalDateTime.ofEpochSecond(APERTURA / 1000, 0, ZoneOffset.UTC);
        service.fetchRange(symbol, "1h", apertura, apertura);
    }

    @Test
    @DisplayName("Caben un símbolo de 12 letras y volúmenes de billones (#185)")
    void simbolo_largo_y_volumen_enorme() {
        String volumen = "5000000000000.12345678";
        guardar("1000SATSUSDT", "[[" + APERTURA + ",\"1\",\"2\",\"0.5\",\"1.5\",\"" + volumen + "\","
                + (APERTURA + 1) + ",\"" + volumen + "\",7,\"" + volumen + "\",\"" + volumen + "\"]]");
        jdbc.update("INSERT INTO cobertura_velas (symbol, time_interval, cubierto_desde) VALUES (?, ?, ?)",
                "1000SATSUSDT", "1h", APERTURA);

        Vela vela = velas.findBySymbolAndIntervalOrderByOpenTimeAsc("1000SATSUSDT", "1h").getFirst();

        BigDecimal esperado = new BigDecimal(volumen);
        assertEquals(esperado, vela.getVolume());
        assertEquals(esperado, vela.getQuoteVolume());
        assertEquals(esperado, vela.getTakerBaseVolume());
        assertEquals(esperado, vela.getTakerQuoteVolume());
    }

    @Test
    @DisplayName("Volver a guardar una vela cambia todas sus columnas (#185)")
    void el_segundo_guardado_cambia_todas_las_columnas() {
        guardar("BTCUSDT", "[[" + APERTURA + ",\"1\",\"2\",\"3\",\"4\",\"5\"," + (APERTURA + 1) + ",\"6\",7,\"8\",\"9\"]]");
        guardar("BTCUSDT", "[[" + APERTURA + ",\"11\",\"12\",\"13\",\"14\",\"15\"," + (APERTURA + 2)
                + ",\"16\",17,\"18\",\"19\"]]");

        Map<String, Object> fila = jdbc.queryForMap("SELECT open, high, low, close, volume, close_time, "
                + "quote_volume, trades, taker_base_volume, taker_quote_volume FROM vela WHERE symbol = 'BTCUSDT'");

        Map<String, Integer> esperado = Map.of("open", 11, "high", 12, "low", 13, "close", 14, "volume", 15,
                "quote_volume", 16, "trades", 17, "taker_base_volume", 18, "taker_quote_volume", 19);
        esperado.forEach((columna, valor) -> assertEquals(0,
                new BigDecimal(valor).compareTo(new BigDecimal(fila.get(columna).toString())), columna));
        assertEquals(APERTURA + 2, ((Number) fila.get("close_time")).longValue());
    }
}
