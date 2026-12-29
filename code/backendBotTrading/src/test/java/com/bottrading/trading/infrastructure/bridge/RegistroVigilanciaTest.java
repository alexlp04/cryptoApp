package com.bottrading.trading.infrastructure.bridge;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.test.context.ActiveProfiles;

import com.bottrading.strategy.domain.InstanciaEstrategia;
import com.bottrading.strategy.domain.InstanciaEstrategiaRepository;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("schema")
class RegistroVigilanciaTest {

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private InstanciaEstrategiaRepository instancias;

    private final RelojManual reloj = new RelojManual();
    private Long id;

    @BeforeEach
    void crearEstrategia() {
        id = instancias.save(InstanciaEstrategia.inicializar("S", null, "1h", List.of("BTCUSDT"), false, 905L,
                new BigDecimal("0.02"), new BigDecimal("100"))).getId();
    }

    /** Reloj que solo avanza cuando el test lo dice. */
    private static final class RelojManual extends Clock {
        private Instant ahora = Instant.ofEpochMilli(1_800_000_000_000L);

        void avanzar(Duration duracion) {
            ahora = ahora.plus(duracion);
        }

        @Override
        public Instant instant() {
            return ahora;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }

    private RegistroVigilancia registro() {
        return new RegistroVigilancia(jdbc, reloj);
    }

    private long ahora() {
        return reloj.millis();
    }

    @Test
    @DisplayName("Solo figura la moneda callada más de 5 minutos (#181)")
    void solo_figura_la_moneda_callada() {
        RegistroVigilancia registro = registro();
        registro.iniciar(id, List.of("BTCUSDT", "ETHUSDT"));
        registro.anotar(id, Map.of("BTCUSDT", ahora(), "ETHUSDT", ahora()));

        reloj.avanzar(Duration.ofMinutes(5));
        assertEquals(Map.of(), registro.sinDatos());

        reloj.avanzar(Duration.ofSeconds(1));
        registro.anotar(id, Map.of("BTCUSDT", ahora()));
        assertEquals(Map.of(id, List.of("ETHUSDT")), registro.sinDatos());
    }

    @Test
    @DisplayName("Recién lanzada no figura, aunque el motor mande una hora antigua; después sí (#181)")
    void el_margen_cuenta_desde_el_lanzamiento() {
        RegistroVigilancia registro = registro();
        registro.iniciar(id, List.of("BTCUSDT"));
        registro.anotar(id, Map.of("BTCUSDT", ahora() - Duration.ofHours(3).toMillis()));
        assertEquals(Map.of(), registro.sinDatos());

        reloj.avanzar(Duration.ofMinutes(5).plusSeconds(1));
        assertEquals(Map.of(id, List.of("BTCUSDT")), registro.sinDatos());
    }

    @Test
    @DisplayName("Una estrategia parada deja de figurar, pero su fila se conserva (#181)")
    void olvidar_no_borra_la_fila() {
        RegistroVigilancia registro = registro();
        registro.iniciar(id, List.of("BTCUSDT"));
        registro.anotar(id, Map.of("BTCUSDT", 5L));
        reloj.avanzar(Duration.ofHours(1));

        registro.olvidar(id);

        assertEquals(Map.of(), registro.sinDatos());
        assertEquals(Map.of("BTCUSDT", 5L), registro().guardada(id));
    }

    @Test
    @DisplayName("Lo guardado se lee desde otra instancia y nunca retrocede (#181)")
    void lo_guardado_no_retrocede() {
        registro().anotar(id, Map.of("BTCUSDT", 100L, "ETHUSDT", 200L));
        registro().anotar(id, Map.of("BTCUSDT", 50L, "ETHUSDT", 300L));

        assertEquals(Map.of("BTCUSDT", 100L, "ETHUSDT", 300L), registro().guardada(id));
    }

    @Test
    @DisplayName("Una señal guarda la hora actual en el momento, aunque acabe de escribirse (#181)")
    void una_senal_guarda_en_el_momento() {
        RegistroVigilancia registro = registro();
        registro.anotar(id, Map.of("BTCUSDT", ahora()));
        reloj.avanzar(Duration.ofSeconds(1));

        registro.anotarSenal(id, "BTCUSDT");

        assertEquals(Map.of("BTCUSDT", ahora()), registro.guardada(id));
    }

    @Test
    @DisplayName("Varios latidos en un minuto hacen una sola escritura por moneda (#181)")
    void una_escritura_por_minuto() {
        JdbcTemplate base = mock(JdbcTemplate.class);
        RegistroVigilancia registro = new RegistroVigilancia(base, reloj);

        for (int latido = 0; latido < 4; latido++) {
            registro.anotar(id, Map.of("BTCUSDT", ahora()));
            reloj.avanzar(Duration.ofSeconds(15));
        }
        verify(base, times(1)).update(anyString(), any(), any(), any());

        registro.anotar(id, Map.of("BTCUSDT", ahora()));
        verify(base, times(2)).update(anyString(), any(), any(), any());
    }

    @Test
    @DisplayName("Un fallo de la base al escribir no se propaga; al leer, sí (#181)")
    void fallos_de_la_base() {
        JdbcTemplate base = mock(JdbcTemplate.class);
        DataAccessResourceFailureException caida = new DataAccessResourceFailureException("sin base");
        when(base.update(anyString(), any(), any(), any())).thenThrow(caida);
        org.mockito.Mockito.doThrow(caida).when(base).query(anyString(), any(RowCallbackHandler.class), any());
        RegistroVigilancia registro = new RegistroVigilancia(base, reloj);

        assertDoesNotThrow(() -> registro.anotar(id, Map.of("BTCUSDT", ahora())));
        assertDoesNotThrow(() -> registro.anotarSenal(id, "BTCUSDT"));
        assertThrows(DataAccessResourceFailureException.class, () -> registro.guardada(id));
    }
}
