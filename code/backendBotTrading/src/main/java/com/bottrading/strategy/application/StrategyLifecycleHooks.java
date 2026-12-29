package com.bottrading.strategy.application;

import java.util.concurrent.TimeUnit;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationStartedEvent;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.bottrading.strategy.application.port.in.StrategyLifecycleUseCase;

import lombok.extern.slf4j.Slf4j;

/**
 * Engancha el ciclo de vida de las estrategias al de la aplicación (operación 24/7).
 *
 * <p>Apagar la app (exit, SIGTERM de docker stop, reinicio) PAUSA las estrategias —fondos en
 * reserva, reanudables con 'start' o solas al arrancar con autoresume— en vez de liquidarlas. Liquidar es una orden explícita ('term').
 * ContextClosedEvent se publica antes de destruir los beans, con la BBDD aún disponible.
 *
 * <p>Lo que no arranca (la base o Python aún no están listos) se reintenta cada 5 minutos. Los tres métodos son
 * synchronized: el apagado espera a que acabe una reanudación a medias y, desde que empieza, no se reanuda nada más.
 */
@Slf4j
@Component
public class StrategyLifecycleHooks {

    private final StrategyLifecycleUseCase lifecycle;
    private final boolean autoResume;
    private boolean apagando;

    /** autoResume (CRYPTOAPP_AUTORESUME): reanudar solas, al arrancar, las estrategias que estaban en marcha. */
    public StrategyLifecycleHooks(StrategyLifecycleUseCase lifecycle,
            @Value("${cryptoapp.autoresume:false}") boolean autoResume) {
        this.lifecycle = lifecycle;
        this.autoResume = autoResume;
    }

    /** Se publica antes de los CommandLineRunner: el REPL de AppBot bloquea y ApplicationReadyEvent no llegaría. */
    @EventListener(ApplicationStartedEvent.class)
    public synchronized void alArrancar() {
        if (apagando) {
            return;
        }
        lifecycle.reconciliarEstadoConRuntime();
        if (autoResume) {
            lifecycle.reanudarMarcadas();
        }
    }

    @Scheduled(initialDelay = 5, fixedDelay = 5, timeUnit = TimeUnit.MINUTES)
    public synchronized void reintentarReanudacion() {
        if (autoResume && !apagando) {
            lifecycle.reanudarMarcadas();
        }
    }

    @EventListener(ContextClosedEvent.class)
    public synchronized void alApagar() {
        apagando = true;
        log.info("Apagando: pausando las estrategias activas (fondos en reserva)...");
        lifecycle.pausarPorApagado();
    }

    /** Sin synchronized: /health la consulta y no debe esperar a una reanudación en curso. */
    public boolean reanudacionAutomatica() {
        return autoResume;
    }
}
