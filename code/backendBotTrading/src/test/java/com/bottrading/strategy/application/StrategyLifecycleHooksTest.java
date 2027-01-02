package com.bottrading.strategy.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.InOrder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.bottrading.strategy.application.port.in.StrategyLifecycleUseCase;
import com.bottrading.strategy.application.port.out.InstanciaEstrategiaRepositoryPort;
import com.bottrading.strategy.domain.EstadoEstrategia;
import com.bottrading.strategy.domain.InstanciaEstrategia;
import com.bottrading.trading.application.port.in.AccountingUseCase;
import com.bottrading.trading.application.port.in.ProcessSignalUseCase;
import com.bottrading.trading.application.port.in.RealModeUseCase;
import com.bottrading.trading.infrastructure.bridge.StrategyRuntimeCoordinator;

@DisplayName("Reintento de las estrategias que no arrancaron (#181)")
class StrategyLifecycleHooksTest {

    private final StrategyLifecycleUseCase lifecycle = mock(StrategyLifecycleUseCase.class);

    @Test
    @DisplayName("Con la reanudación automática, el reintento reanuda las marcadas")
    void retry_resumes_marked_strategies() {
        new StrategyLifecycleHooks(lifecycle, true).reintentarReanudacion();

        verify(lifecycle).reanudarMarcadas();
    }

    @Test
    @DisplayName("Sin reanudación automática, el reintento no hace nada")
    void retry_does_nothing_without_autoresume() {
        new StrategyLifecycleHooks(lifecycle, false).reintentarReanudacion();

        verify(lifecycle, never()).reanudarMarcadas();
    }

    @Test
    @DisplayName("Después de empezar a apagar, ni el reintento ni el arranque reanudan nada")
    void nothing_is_resumed_after_shutdown_started() {
        StrategyLifecycleHooks hooks = new StrategyLifecycleHooks(lifecycle, true);
        hooks.alApagar();

        hooks.reintentarReanudacion();
        hooks.alArrancar();

        verify(lifecycle, never()).reanudarMarcadas();
    }

    @RepeatedTest(20)
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    @DisplayName("Si el apagado llega durante un reintento, espera a que acabe y pausa después")
    void shutdown_waits_for_a_retry_in_progress() throws InterruptedException {
        StrategyLifecycleHooks hooks = new StrategyLifecycleHooks(lifecycle, true);

        apagarMientrasSeReanuda(hooks, hooks::reintentarReanudacion);
    }

    @RepeatedTest(20)
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    @DisplayName("Si el apagado llega durante el arranque, también espera y pausa después")
    void shutdown_waits_for_startup_in_progress() throws InterruptedException {
        StrategyLifecycleHooks hooks = new StrategyLifecycleHooks(lifecycle, true);

        apagarMientrasSeReanuda(hooks, hooks::alArrancar);
    }

    private void apagarMientrasSeReanuda(StrategyLifecycleHooks hooks, Runnable reanudacion)
            throws InterruptedException {
        CountDownLatch reanudando = new CountDownLatch(1);
        CountDownLatch terminar = new CountDownLatch(1);
        doAnswer(invocation -> {
            reanudando.countDown();
            terminar.await();
            return null;
        }).when(lifecycle).reanudarMarcadas();
        Thread reintento = new Thread(reanudacion);
        Thread apagado = new Thread(hooks::alApagar);

        reintento.start();
        reanudando.await();
        apagado.start();
        // Hasta que el apagado se queda esperando el candado, o termina sin haber esperado.
        while (apagado.getState() != Thread.State.BLOCKED && apagado.isAlive()) {
            Thread.onSpinWait();
        }
        verify(lifecycle, never()).pausarPorApagado();
        terminar.countDown();
        reintento.join();
        apagado.join();

        InOrder orden = inOrder(lifecycle);
        orden.verify(lifecycle).reanudarMarcadas();
        orden.verify(lifecycle).pausarPorApagado();
    }

    @Test
    @DisplayName("Lo que no arranca se reintenta hasta quedar ACTIVA; lo parado a mano no vuelve")
    void failed_start_is_retried_but_manual_stop_is_not() {
        InstanciaEstrategia estrategia = InstanciaEstrategia.inicializar("S", "m", "1h", List.of("BTCUSDT"),
                false, 1L, new BigDecimal("0.01"), new BigDecimal("100"));
        estrategia.setId(1L);
        estrategia.setEstado(EstadoEstrategia.DETENIDA);
        estrategia.setReanudarAlArrancar(true);
        InstanciaEstrategiaRepositoryPort repo = mock(InstanciaEstrategiaRepositoryPort.class);
        when(repo.findByIdWithLock(1L)).thenReturn(Optional.of(estrategia));
        when(repo.save(estrategia)).thenReturn(estrategia);
        when(repo.findByEstadoAndReanudarAlArrancarTrue(EstadoEstrategia.DETENIDA)).thenAnswer(invocation ->
                estrategia.getEstado() == EstadoEstrategia.DETENIDA && estrategia.isReanudarAlArrancar()
                        ? List.of(estrategia)
                        : List.of());
        StrategyRuntimeCoordinator runtime = mock(StrategyRuntimeCoordinator.class);
        doThrow(new IllegalStateException("sin python")).doNothing()
                .when(runtime).ejecutarTradeEnTiempoReal(any(), any());
        StrategyLifecycleApplicationService service = new StrategyLifecycleApplicationService(repo,
                mock(AccountingUseCase.class), mock(ProcessSignalUseCase.class), runtime,
                mock(RealModeUseCase.class), new TransactionTemplate(mock(PlatformTransactionManager.class)),
                mock(com.bottrading.strategy.application.port.out.ComprobarDatosExternosPort.class));
        StrategyLifecycleHooks hooks = new StrategyLifecycleHooks(service, true);

        hooks.alArrancar();
        assertEquals(EstadoEstrategia.DETENIDA, estrategia.getEstado());

        hooks.reintentarReanudacion();
        assertEquals(EstadoEstrategia.ACTIVA, estrategia.getEstado());

        service.detenerEstrategia(1L);
        hooks.reintentarReanudacion();
        assertEquals(EstadoEstrategia.DETENIDA, estrategia.getEstado());
        verify(runtime, times(2)).ejecutarTradeEnTiempoReal(any(), any());
    }
}
