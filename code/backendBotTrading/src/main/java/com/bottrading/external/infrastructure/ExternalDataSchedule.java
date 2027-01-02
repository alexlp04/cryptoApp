package com.bottrading.external.infrastructure;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.bottrading.external.application.ExternalDataService;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;

/**
 * Cuándo se descargan los datos externos.
 *
 * <p>Spring tiene un solo hilo para todos los {@code @Scheduled}, y de él dependen los reintentos de ventas y la
 * reanudación de estrategias: estos métodos solo encargan el trabajo a un hilo propio y vuelven. Al ser uno
 * solo, las descargas programadas van de una en una; con las de {@code fetch} las ordena el servicio.
 */
@Slf4j
@Component
public class ExternalDataSchedule {

    private final ExternalDataService datos;
    private final ExecutorService hilo = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().name("datos-externos").daemon().factory());

    public ExternalDataSchedule(ExternalDataService datos) {
        this.datos = datos;
    }

    @Scheduled(initialDelay = 3, timeUnit = TimeUnit.MINUTES)
    public void seriesAlArrancar() {
        encargar(datos::descargarSeries);
    }

    @Scheduled(cron = "0 10 1 * * *", zone = "UTC")
    public void seriesCadaNoche() {
        encargar(datos::descargarSeries);
    }

    @Scheduled(initialDelay = 5, fixedDelay = 240, timeUnit = TimeUnit.MINUTES)
    public void titulares() {
        encargar(datos::descargarTitulares);
    }

    private void encargar(Runnable descarga) {
        if (datos.activo() && !hilo.isShutdown()) {
            hilo.execute(descarga);
        }
    }

    /** Interrumpe la descarga en marcha y espera a que el puente cierre su proceso Python. */
    @PreDestroy
    public void apagar() {
        hilo.shutdownNow();
        try {
            if (!hilo.awaitTermination(5, TimeUnit.SECONDS)) {
                log.warn("La descarga de datos externos no ha parado a tiempo");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
