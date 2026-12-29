package com.bottrading.external.infrastructure;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.bottrading.external.application.ExternalDataService;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;

/**
 * Cuándo se descargan los datos externos.
 *
 * <p>Spring tiene un solo hilo para todos los {@code @Scheduled}, y de él dependen los reintentos de ventas y la
 * reanudación de estrategias: estos métodos solo encargan el trabajo a un hilo propio y vuelven. Nunca hay dos
 * descargas a la vez; la que llega con otra en marcha se salta.
 */
@Slf4j
@Component
public class ExternalDataSchedule {

    private final ExternalDataService datos;
    private final ExecutorService hilo = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().name("datos-externos").daemon().factory());
    private final AtomicBoolean ocupado = new AtomicBoolean();

    public ExternalDataSchedule(ExternalDataService datos) {
        this.datos = datos;
    }

    @Scheduled(initialDelay = 3, timeUnit = TimeUnit.MINUTES)
    public void seriesAlArrancar() {
        encargar("series", datos::descargarSeries);
    }

    @Scheduled(cron = "0 10 1 * * *", zone = "UTC")
    public void seriesCadaNoche() {
        encargar("series", datos::descargarSeries);
    }

    @Scheduled(initialDelay = 5, fixedDelay = 240, timeUnit = TimeUnit.MINUTES)
    public void titulares() {
        encargar("titulares", datos::descargarTitulares);
    }

    private void encargar(String tipo, Runnable descarga) {
        if (!datos.activo() || hilo.isShutdown()) {
            return;
        }
        if (!ocupado.compareAndSet(false, true)) {
            log.info("Hay una descarga en marcha: se salta la de {}", tipo);
            return;
        }
        hilo.execute(() -> {
            try {
                descarga.run();
            } finally {
                ocupado.set(false);
            }
        });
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
