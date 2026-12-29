package com.bottrading.external.infrastructure;

import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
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
    @DisplayName("Una descarga bloqueada no retiene a quien la encarga, otra se salta y apagar la interrumpe (#183)")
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
    @DisplayName("Al acabar una descarga se admite la siguiente (#183)")
    void despues_de_una_va_otra() {
        when(datos.activo()).thenReturn(true);
        ExternalDataSchedule horario = new ExternalDataSchedule(datos);

        horario.seriesCadaNoche();
        verify(datos, timeout(1000)).descargarSeries();
        // El turno se libera justo después de que la descarga vuelva: se insiste hasta que entra la siguiente.
        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
            while (llamadas("descargarTitulares") == 0) {
                horario.titulares();
                Thread.sleep(10);
            }
        });
        horario.apagar();
    }

    private long llamadas(String metodo) {
        return mockingDetails(datos).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals(metodo)).count();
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
