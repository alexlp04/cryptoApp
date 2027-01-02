package com.bottrading.external.infrastructure;

import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.bottrading.external.application.ExternalDataService;

class ExternalDataScheduleTest {

    private final ExternalDataService datos = mock(ExternalDataService.class);

    @Test
    @DisplayName("Una descarga bloqueada no retiene a quien la encarga, otra espera su turno y apagar las anula (#183)")
    void descarga_bloqueada() throws InterruptedException {
        CountDownLatch empezada = new CountDownLatch(1);
        CountDownLatch interrumpida = new CountDownLatch(1);
        when(datos.activo()).thenReturn(true);
        doAnswer(invocation -> {
            empezada.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException e) {
                interrumpida.countDown();
            }
            return null;
        }).when(datos).descargarSeries();
        ExternalDataSchedule horario = new ExternalDataSchedule(datos);

        assertTimeoutPreemptively(Duration.ofSeconds(1), horario::seriesAlArrancar);
        assertTrue(empezada.await(1, TimeUnit.SECONDS));
        assertTimeoutPreemptively(Duration.ofSeconds(1), horario::titulares);

        horario.apagar();

        assertTrue(interrumpida.await(1, TimeUnit.SECONDS));
        verify(datos, never()).descargarTitulares();
    }

    @Test
    @DisplayName("Dos descargas pedidas a la vez se hacen las dos (#183)")
    void dos_a_la_vez() throws InterruptedException {
        // Con latch y no con verify(timeout()): descargarSeries es synchronized y verify esperaría con su monitor cogido.
        CountDownLatch hechas = new CountDownLatch(2);
        when(datos.activo()).thenReturn(true);
        doAnswer(invocation -> {
            hechas.countDown();
            return null;
        }).when(datos).descargarSeries();
        doAnswer(invocation -> {
            hechas.countDown();
            return null;
        }).when(datos).descargarTitulares();
        ExternalDataSchedule horario = new ExternalDataSchedule(datos);

        horario.seriesCadaNoche();
        horario.titulares();

        assertTrue(hechas.await(1, TimeUnit.SECONDS));
        horario.apagar();
    }

    @Test
    @DisplayName("Apagada, no llama a nada (#183)")
    void apagada() {
        ExternalDataSchedule horario = new ExternalDataSchedule(datos);

        horario.seriesAlArrancar();
        horario.seriesCadaNoche();
        horario.titulares();
        horario.apagar();

        verify(datos, never()).descargarSeries();
        verify(datos, never()).descargarTitulares();
    }
}
