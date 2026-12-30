package com.bottrading.interfaces.cli.commands;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import com.bottrading.market.application.FetchService;
import com.bottrading.market.domain.Vela;
import com.bottrading.market.domain.VelaRepository;
import com.bottrading.market.infrastructure.persistence.VelaPersistenceAdapter;
import com.bottrading.shared.utils.CommandParser;
import com.bottrading.trading.infrastructure.bridge.PythonBridgeFacade;
import com.bottrading.trading.infrastructure.bridge.PythonBridgeRequest;
import com.sun.net.httpserver.HttpServer;

/**
 * Pedir pocos días cuando el historial guardado acaba antes no debe dejar un hueco en medio. Repositorio real
 * (H2); el motor Python y Binance son falsos y solo interesa desde qué instante se les pide.
 */
@DataJpaTest
@ActiveProfiles("test")
class FetchSinHuecoJpaTest {

    private static final long HORA = 3_600_000L;
    private static final long DIA = 24 * HORA;

    @Autowired
    private VelaRepository velas;

    @Autowired
    private JdbcTemplate jdbc;

    private final PythonBridgeFacade bridge = mock(PythonBridgeFacade.class);
    private final List<Long> pedidoABinance = new ArrayList<>();
    private HttpServer binance;
    private FetchService service;

    @BeforeEach
    void setUp() throws Exception {
        when(bridge.execute(any())).thenReturn(0);

        // cobertura_velas no tiene entidad: con el esquema generado por Hibernate hay que crearla.
        jdbc.execute("CREATE TABLE IF NOT EXISTS cobertura_velas (symbol VARCHAR(20), time_interval VARCHAR(10), "
                + "cubierto_desde BIGINT, PRIMARY KEY (symbol, time_interval))");

        binance = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        binance.createContext("/klines", exchange -> {
            String query = exchange.getRequestURI().getQuery();
            pedidoABinance.add(Long.parseLong(query.replaceAll(".*startTime=(\\d+).*", "$1")));
            exchange.sendResponseHeaders(200, 2);
            exchange.getResponseBody().write("[]".getBytes());
            exchange.close();
        });
        binance.start();
        System.setProperty("cryptoapp.binance.klines-url",
                "http://127.0.0.1:" + binance.getAddress().getPort() + "/klines");
        service = new FetchService(new VelaPersistenceAdapter(velas, jdbc), jdbc, bridge);
    }

    @AfterEach
    void tearDown() {
        System.clearProperty("cryptoapp.binance.klines-url");
        binance.stop(0);
    }

    private long guardarVelaDeHace(int dias) {
        long apertura = (System.currentTimeMillis() - dias * DIA) / HORA * HORA;
        velas.saveAndFlush(new Vela("BTCUSDT", "1h", apertura, null, null, null, null, null,
                apertura + HORA - 1, null, null, null, null));
        return apertura;
    }

    private void comando(String linea) throws Exception {
        var context = CliTestContexts.create("", out -> { }, 13, service, 14, new FetchGapDetector(velas));
        new FetchCommand().execute(linea.split(" "), context);
    }

    /** El instante que se le pasa al motor Python (tercer argumento). */
    private long pedidoAPython() throws Exception {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<PythonBridgeRequest<Integer>> peticion = ArgumentCaptor.forClass(PythonBridgeRequest.class);
        verify(bridge).execute(peticion.capture());
        return Long.parseLong(peticion.getValue().args().get(2));
    }

    @Test
    @DisplayName("fetch -d 30 con velas hasta hace 90 días descarga desde la última guardada (#185)")
    void full_refresh_empieza_en_la_ultima_guardada() throws Exception {
        long ultima = guardarVelaDeHace(90);

        comando("fetch -tf 1h -coins BTCUSDT -d 30");

        assertEquals(ultima, pedidoAPython());
    }

    @Test
    @DisplayName("fetch -d 30 sin velas anteriores descarga desde hace 30 días (#185)")
    void full_refresh_sin_velas_anteriores() throws Exception {
        long antes = System.currentTimeMillis();
        guardarVelaDeHace(10); // dentro de la ventana: se borra y no cuenta

        comando("fetch -tf 1h -coins BTCUSDT -d 30");

        long desfase = pedidoAPython() - (antes - 30 * DIA);
        assertEquals(true, desfase >= 0 && desfase < 60_000, "desfase " + desfase);
        assertEquals(0, velas.count());
    }

    @Test
    @DisplayName("--detect-gaps -d 30 con velas hasta hace 90 días rellena desde la última guardada (#185)")
    void detect_gaps_empieza_en_la_ultima_guardada() throws Exception {
        long ultima = guardarVelaDeHace(90);

        comando("fetch -tf 1h -coins BTCUSDT -d 30 --detect-gaps");

        assertEquals(ultima, pedidoABinance.getFirst());
        assertEquals(1, velas.count(), "el relleno de huecos no borra velas");
    }

    @Test
    @DisplayName("--detect-gaps -d 30 sin velas anteriores rellena desde hace 30 días (#185)")
    void detect_gaps_sin_velas_anteriores() throws Exception {
        long antes = System.currentTimeMillis();

        comando("fetch -tf 1h -coins BTCUSDT -d 30 --detect-gaps");

        long desfase = pedidoABinance.getFirst() - (antes - 30 * DIA);
        assertEquals(true, desfase > -2_000 && desfase < 60_000, "desfase " + desfase);
    }
}
