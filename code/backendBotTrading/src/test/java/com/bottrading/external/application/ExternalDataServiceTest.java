package com.bottrading.external.application;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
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
    private final ExternalDataService servicio = new ExternalDataService(motor, repositorio, true,
            Clock.fixed(AHORA, ZoneOffset.UTC));

    private static Descarga descarga(Map<String, String> errores) {
        return new Descarga(List.of(new Valor("vix", "", HOY, 15)), List.of(), errores);
    }

    @Test
    @DisplayName("Sin nada guardado, o si falta alguna serie, se pide todo el histórico (#183)")
    void pide_todo_si_falta_una_serie() {
        Set<String> sinDolar = new HashSet<>(ExternalDataService.SERIES);
        sinDolar.remove("dolar");
        when(repositorio.nombresGuardados()).thenReturn(sinDolar);
        when(motor.descargarSeries(any(), any())).thenReturn(descarga(Map.of()));

        servicio.descargarSeries();

        verify(motor).descargarSeries(DESDE_EL_PRINCIPIO, HOY);
    }

    @Test
    @DisplayName("Con todas las series, solo los últimos 10 días, y se guarda lo que llega (#183)")
    void pide_los_ultimos_diez_dias() {
        when(repositorio.nombresGuardados()).thenReturn(ExternalDataService.SERIES);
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
}
