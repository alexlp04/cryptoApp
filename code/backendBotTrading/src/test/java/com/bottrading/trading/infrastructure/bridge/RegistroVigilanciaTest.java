package com.bottrading.trading.infrastructure.bridge;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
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
    @DisplayName("Un latido usa la base una vez; si falla, ni se propaga ni se reintenta hasta pasado un minuto (#181)")
    void un_latido_es_una_sola_operacion_por_minuto() {
        JdbcTemplate base = mock(JdbcTemplate.class);
        when(base.batchUpdate(anyString(), anyList()))
                .thenThrow(new DataAccessResourceFailureException("sin base"));
        RegistroVigilancia registro = new RegistroVigilancia(base, reloj);
        Map<String, Long> latido = Map.of("BTCUSDT", ahora(), "ETHUSDT", ahora(), "SOLUSDT", ahora());

        assertDoesNotThrow(() -> registro.anotar(id, latido));
        reloj.avanzar(Duration.ofSeconds(59));
        registro.anotar(id, latido);
        verify(base, times(1)).batchUpdate(anyString(), anyList());
        verifyNoMoreInteractions(base);

        reloj.avanzar(Duration.ofSeconds(1));
        registro.anotar(id, latido);
        verify(base, times(2)).batchUpdate(anyString(), anyList());
    }

    @Test
    @DisplayName("Una línea sin horas no usa la base ni gasta el turno del minuto (#181)")
    void sin_horas_no_se_escribe() {
        JdbcTemplate base = mock(JdbcTemplate.class);
        RegistroVigilancia registro = new RegistroVigilancia(base, reloj);

        registro.anotar(id, Map.of());
        verifyNoInteractions(base);

        registro.anotar(id, Map.of("BTCUSDT", ahora()));
        verify(base).batchUpdate(anyString(), anyList());
    }

    @Test
    @DisplayName("Un fallo de la base al guardar una señal no se propaga; al leer, sí (#181)")
    void fallos_de_la_base() {
        JdbcTemplate base = mock(JdbcTemplate.class);
        DataAccessResourceFailureException caida = new DataAccessResourceFailureException("sin base");
        when(base.update(anyString(), any(), any(), any())).thenThrow(caida);
        org.mockito.Mockito.doThrow(caida).when(base).query(anyString(), any(RowCallbackHandler.class), any());
        RegistroVigilancia registro = new RegistroVigilancia(base, reloj);

        assertDoesNotThrow(() -> registro.anotarSenal(id, "BTCUSDT"));
        assertThrows(DataAccessResourceFailureException.class, () -> registro.guardada(id));
    }

    @Test
    @DisplayName("Las series que faltan se quedan en memoria hasta que llegan o se para la estrategia (#192)")
    void series_que_faltan() {
        RegistroVigilancia registro = new RegistroVigilancia(
                org.mockito.Mockito.mock(org.springframework.jdbc.core.JdbcTemplate.class));

        registro.anotarSinExternos(1L, java.util.List.of("funding"));
        registro.anotarSinExternos(2L, java.util.List.of("vix"));
        assertEquals(java.util.Map.of(1L, java.util.List.of("funding"), 2L, java.util.List.of("vix")),
                registro.sinExternos());

        registro.anotarSinExternos(1L, java.util.List.of());
        registro.olvidar(2L);
        assertEquals(java.util.Map.of(), registro.sinExternos());
    }
}
