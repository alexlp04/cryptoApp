package com.bottrading.external.application;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataAccessResourceFailureException;

import com.bottrading.external.application.port.out.ExternalDataEnginePort;
import com.bottrading.external.application.port.out.ExternalDataEnginePort.Descarga;
import com.bottrading.external.application.port.out.ExternalDataEnginePort.Valor;
import com.bottrading.external.infrastructure.persistence.ExternalDataRepository;

class ExternalDataServiceTest {

    private static final Instant AHORA = Instant.parse("2026-12-29T01:10:00Z");
    private static final LocalDate HOY = LocalDate.of(2026, 12, 29);
    private static final LocalDate DESDE_EL_PRINCIPIO = LocalDate.of(2017, 1, 1);

    private final ExternalDataEnginePort motor = mock(ExternalDataEnginePort.class);
    private final ExternalDataRepository repositorio = mock(ExternalDataRepository.class);
    private final ApplicationEventPublisher eventos = mock(ApplicationEventPublisher.class);
    private final Reloj reloj = new Reloj();
    private final ExternalDataService servicio = servicio(true);

    private ExternalDataService servicio(boolean activo) {
        return new ExternalDataService(motor, repositorio, activo, reloj, eventos);
    }

    private static Map<String, LocalDate> todasEn(LocalDate fecha) {
        return ExternalDataService.SERIES.stream().collect(Collectors.toMap(s -> s, s -> fecha));
    }

    private static final class Reloj extends Clock {
        private Instant ahora = AHORA;

        void avanzar(Duration tiempo) {
            ahora = ahora.plus(tiempo);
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
        public Clock withZone(ZoneId zona) {
            return this;
        }
    }

    private static Descarga descarga(Map<String, String> errores) {
        return new Descarga(List.of(new Valor("vix", "", HOY, 15)), List.of(), errores);
    }

    @Test
    @DisplayName("Sin nada guardado, o si falta alguna serie, se pide todo el histórico (#183)")
    void pide_todo_si_falta_una_serie() {
        Map<String, LocalDate> sinDolar = new HashMap<>(todasEn(HOY));
        sinDolar.remove("dolar");
        when(repositorio.ultimaFechaPorSerie()).thenReturn(sinDolar);
        when(motor.descargarSeries(any(), any())).thenReturn(descarga(Map.of()));

        servicio.descargarSeries();

        verify(motor).descargarSeries(DESDE_EL_PRINCIPIO, HOY);
    }

    @Test
    @DisplayName("Con todas las series al día, solo los últimos 10 días, y se guarda lo que llega (#183)")
    void pide_los_ultimos_diez_dias() {
        when(repositorio.ultimaFechaPorSerie()).thenReturn(todasEn(HOY));
        when(motor.descargarSeries(any(), any())).thenReturn(descarga(Map.of()));

        servicio.descargarSeries();

        verify(motor).descargarSeries(LocalDate.of(2026, 12, 19), HOY);
        verify(repositorio).guardarValores(descarga(Map.of()).valores(), AHORA.toEpochMilli());
    }

    @Test
    @DisplayName("El error de una fuente dura hasta que vuelve a ir bien, también si el motor entero falla (#183)")
    void los_errores_duran_hasta_que_la_fuente_va_bien() {
        when(motor.descargarSeries(any(), any()))
                .thenReturn(descarga(Map.of("fred", "HTTP 500")))
                .thenThrow(new IllegalStateException("x".repeat(1000)))
                .thenReturn(descarga(Map.of()));
        when(motor.descargarTitulares()).thenReturn(descarga(Map.of("biz", "vacía")));

        servicio.descargarSeries();
        servicio.descargarTitulares();
        assertEquals(Map.of("fred", "HTTP 500", "biz", "vacía"), servicio.errores());

        assertDoesNotThrow(servicio::descargarSeries);
        assertEquals(Map.of("fred", "HTTP 500", "biz", "vacía", "series", "x".repeat(200)), servicio.errores());

        servicio.descargarSeries();
        assertEquals(Map.of("biz", "vacía"), servicio.errores());
    }

    @Test
    @DisplayName("Un fallo de la base no se propaga ni cita lo que se intentaba guardar (#183)")
    void fallo_de_la_base() {
        when(motor.descargarTitulares()).thenReturn(descarga(Map.of()));
        doThrow(new DataAccessResourceFailureException("texto del titular"))
                .when(repositorio).guardarTitulares(any(), anyLong());

        assertDoesNotThrow(servicio::descargarTitulares);

        assertEquals(Map.of("titulares", "no se pudo guardar en la base de datos"), servicio.errores());
    }

    @Test
    @DisplayName("Tras 40 días apagada se pide desde 10 días antes de lo último guardado: no queda hueco (#192)")
    void apagada_cuarenta_dias() {
        when(repositorio.ultimaFechaPorSerie()).thenReturn(todasEn(HOY.minusDays(40)));
        when(motor.descargarSeries(any(), any())).thenReturn(descarga(Map.of()));

        servicio.descargarSeries();

        verify(motor).descargarSeries(HOY.minusDays(50), HOY);
    }

    @Test
    @DisplayName("Manda la serie más atrasada (#192)")
    void manda_la_serie_atrasada() {
        Map<String, LocalDate> ultimas = new HashMap<>(todasEn(HOY));
        ultimas.put("vix", HOY.minusDays(25));
        when(repositorio.ultimaFechaPorSerie()).thenReturn(ultimas);
        when(motor.descargarSeries(any(), any())).thenReturn(descarga(Map.of()));

        servicio.descargarSeries();

        verify(motor).descargarSeries(HOY.minusDays(35), HOY);
    }

    @Test
    @DisplayName("ponerAlDia descarga aunque la descarga programada esté apagada y devuelve los errores (#192)")
    void poner_al_dia_apagada() {
        when(motor.descargarSeries(any(), any())).thenReturn(descarga(Map.of("fred", "HTTP 500")));

        assertEquals(Map.of("fred", "HTTP 500"), servicio(false).ponerAlDia());

        verify(motor).descargarSeries(any(), any());
    }

    @Test
    @DisplayName("ponerAlDia no repite antes de una hora desde una descarga sin errores (#192)")
    void poner_al_dia_no_repite() {
        when(motor.descargarSeries(any(), any())).thenReturn(descarga(Map.of()));

        servicio.descargarSeries();
        reloj.avanzar(Duration.ofMinutes(59));
        assertEquals(Map.of(), servicio.ponerAlDia());
        verify(motor, times(1)).descargarSeries(any(), any());

        reloj.avanzar(Duration.ofMinutes(1));
        servicio.ponerAlDia();
        verify(motor, times(2)).descargarSeries(any(), any());
    }

    @Test
    @DisplayName("Tras un error, ponerAlDia vuelve a intentarlo sin esperar, y nunca lanza (#192)")
    void poner_al_dia_repite_tras_un_error() {
        when(motor.descargarSeries(any(), any()))
                .thenReturn(descarga(Map.of("fred", "HTTP 500")))
                .thenThrow(new IllegalStateException("sin red"))
                .thenReturn(descarga(Map.of()));

        assertEquals(Map.of("fred", "HTTP 500"), servicio.ponerAlDia());
        assertEquals(Map.of("fred", "HTTP 500", "series", "sin red"), servicio.ponerAlDia());
        assertEquals(Map.of(), servicio.ponerAlDia());
    }

    @Test
    @DisplayName("Con el trabajo cancelado no empieza la descarga y la interrupción sigue puesta (#192)")
    void poner_al_dia_interrumpido() {
        Thread.currentThread().interrupt();

        servicio.ponerAlDia();

        assertTrue(Thread.interrupted());
        verify(motor, never()).descargarSeries(any(), any());
    }

    @Test
    @DisplayName("ponerAlDia espera a la descarga en marcha y no la repite (#192)")
    void poner_al_dia_espera_su_turno() throws Exception {
        CountDownLatch empezada = new CountDownLatch(1);
        CountDownLatch soltar = new CountDownLatch(1);
        when(motor.descargarSeries(any(), any())).thenAnswer(x -> {
            empezada.countDown();
            soltar.await(5, TimeUnit.SECONDS);
            return descarga(Map.of());
        });
        CompletableFuture<Void> nocturna = CompletableFuture.runAsync(servicio::descargarSeries);
        assertTrue(empezada.await(5, TimeUnit.SECONDS));

        CompletableFuture<Map<String, String>> fetch = CompletableFuture.supplyAsync(servicio::ponerAlDia);
        Thread.sleep(200);
        assertFalse(fetch.isDone());
        soltar.countDown();

        assertEquals(Map.of(), fetch.get(5, TimeUnit.SECONDS));
        nocturna.get(5, TimeUnit.SECONDS);
        verify(motor, times(1)).descargarSeries(any(), any());
    }

    @Test
    @DisplayName("Solo se avisa si se guarda algo nuevo, con al menos los últimos 30 días (#192)")
    void evento_si_hay_algo_nuevo() {
        when(motor.descargarSeries(any(), any())).thenReturn(descarga(Map.of()));

        servicio.descargarSeries();
        verify(eventos, never()).publishEvent(any(Object.class));

        when(repositorio.guardarValores(any(), anyLong())).thenReturn(1);
        servicio.descargarSeries();
        verify(eventos).publishEvent((Object) new DatosExternosActualizados(HOY.minusDays(30)));
    }

    @Test
    @DisplayName("Si lo nuevo empieza antes, el aviso llega desde ahí; y un oyente que falla no estropea nada (#192)")
    void evento_de_un_hueco_largo() {
        when(motor.descargarSeries(any(), any())).thenReturn(new Descarga(
                List.of(new Valor("vix", "", HOY.minusDays(50), 15)), List.of(), Map.of()));
        when(repositorio.guardarValores(any(), anyLong())).thenReturn(1);
        doThrow(new IllegalStateException("motor caído")).when(eventos).publishEvent(any(Object.class));

        assertDoesNotThrow(servicio::descargarSeries);

        verify(eventos).publishEvent((Object) new DatosExternosActualizados(HOY.minusDays(50)));
        assertEquals(Map.of(), servicio.errores());
    }
}
