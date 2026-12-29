package com.bottrading.trading.infrastructure.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.bottrading.strategy.domain.InstanciaEstrategia;
import com.bottrading.trading.application.port.in.ProcessSignalUseCase;
import com.bottrading.trading.application.port.out.PosicionRepositoryPort;

class StrategyRuntimeCoordinatorTest {

    @Test
    @DisplayName("Una instancia con runtime en marcha no lanza un segundo proceso Python (#82)")
    void second_launch_for_same_instance_is_ignored() throws Exception {
        RealtimeProcessSupervisor supervisor = mock(RealtimeProcessSupervisor.class);
        CountDownLatch release = new CountDownLatch(1);
        when(supervisor.iniciarProcesoPython(any())).thenAnswer(inv -> {
            release.await(); // el primer runtime queda "vivo" hasta que el test lo suelte
            throw new IllegalStateException("fin");
        });
        StrategyRuntimeCoordinator coordinator = new StrategyRuntimeCoordinator(supervisor,
                mock(SignalProtocolParser.class), mock(SignalRetryQueueService.class),
                mock(ProcessSignalUseCase.class), mock(PythonBridgeFacade.class),
                mock(com.bottrading.trading.application.port.out.PosicionRepositoryPort.class),
                mock(RegistroVigilancia.class));
        InstanciaEstrategia inst = InstanciaEstrategia.inicializar("S", null, "1h", List.of("BTCUSDT"), false, 1L,
                new BigDecimal("0.01"), new BigDecimal("100"));
        inst.setId(7L);

        try {
            coordinator.ejecutarTradeEnTiempoReal(inst, List.of("BTCUSDT"));
            coordinator.ejecutarTradeEnTiempoReal(inst, List.of("BTCUSDT"));

            verify(supervisor, timeout(2000).times(1)).iniciarProcesoPython(any());
            assertEquals(1, coordinator.getIdsEstrategiasActivas().size());
            assertTrue(coordinator.getIdsEstrategiasActivas().contains(7L));
        } finally {
            release.countDown();
            coordinator.apagarSistema();
        }
        verify(supervisor, times(1)).iniciarProcesoPython(any());
    }

    private final RealtimeProcessSupervisor supervisor = mock(RealtimeProcessSupervisor.class);
    private final SignalRetryQueueService colaReintentos = mock(SignalRetryQueueService.class);
    private final ProcessSignalUseCase paperTrading = mock(ProcessSignalUseCase.class);

    private final RegistroVigilancia registro = mock(RegistroVigilancia.class);

    private StrategyRuntimeCoordinator coordinador() {
        return new StrategyRuntimeCoordinator(supervisor, mock(SignalProtocolParser.class), colaReintentos,
                paperTrading, mock(PythonBridgeFacade.class), mock(PosicionRepositoryPort.class), registro);
    }

    private static InstanciaEstrategia instancia() {
        InstanciaEstrategia inst = InstanciaEstrategia.inicializar("S", null, "1h", List.of("BTCUSDT"), false, 1L,
                new BigDecimal("0.01"), new BigDecimal("100"));
        inst.setId(7L);
        return inst;
    }

    /** Proceso cuya salida no se cierra hasta que el test lo suelta: está "en marcha". */
    private static final class ProcesoFalso {
        private final Process process = mock(Process.class);
        private final CountDownLatch leyendo = new CountDownLatch(1);
        private final CountDownLatch cerrar = new CountDownLatch(1);
        private final AtomicReference<Thread> lector = new AtomicReference<>();

        private ProcesoFalso() {
            when(process.getInputStream()).thenReturn(new InputStream() {
                @Override
                public int read() {
                    lector.set(Thread.currentThread());
                    leyendo.countDown();
                    esperarSinInterrupciones(cerrar);
                    return -1;
                }
            });
        }
    }

    /** Como una lectura de pipe o un arranque de proceso: la interrupción no los corta. */
    private static void esperarSinInterrupciones(CountDownLatch latch) {
        boolean interrumpido = false;
        while (latch.getCount() > 0) {
            try {
                latch.await();
            } catch (InterruptedException e) {
                interrumpido = true;
            }
        }
        if (interrumpido) {
            Thread.currentThread().interrupt();
        }
    }

    private static void esperar(CountDownLatch latch) throws InterruptedException {
        assertTrue(latch.await(5, TimeUnit.SECONDS), "no ha llegado a ocurrir");
    }

    @Test
    @DisplayName("Parar y arrancar seguido no mata el proceso nuevo (#181)")
    void parar_y_arrancar_seguido_no_mata_el_proceso_nuevo() throws Exception {
        ProcesoFalso viejo = new ProcesoFalso();
        ProcesoFalso nuevo = new ProcesoFalso();
        when(supervisor.iniciarProcesoPython(any())).thenReturn(viejo.process, nuevo.process);
        StrategyRuntimeCoordinator coordinator = coordinador();

        try {
            coordinator.ejecutarTradeEnTiempoReal(instancia(), List.of("BTCUSDT"));
            esperar(viejo.leyendo);
            coordinator.detenerEstrategia(7L);
            coordinator.ejecutarTradeEnTiempoReal(instancia(), List.of("BTCUSDT"));
            esperar(nuevo.leyendo);

            viejo.cerrar.countDown();
            assertTrue(viejo.lector.get().join(java.time.Duration.ofSeconds(5)), "el hilo viejo no termina");

            assertTrue(coordinator.getIdsEstrategiasActivas().contains(7L));
            verify(supervisor, never()).destroyProcessForcibly(nuevo.process);
            verify(colaReintentos, never()).cleanup(7L);
        } finally {
            viejo.cerrar.countDown();
            nuevo.cerrar.countDown();
            coordinator.apagarSistema();
        }
    }

    @Test
    @DisplayName("Una parada pedida mientras el proceso arranca lo destruye en cuanto existe (#181)")
    void parar_durante_el_arranque_destruye_el_proceso() throws Exception {
        ProcesoFalso proceso = new ProcesoFalso();
        CountDownLatch arrancando = new CountDownLatch(1);
        CountDownLatch arrancado = new CountDownLatch(1);
        when(supervisor.iniciarProcesoPython(any())).thenAnswer(inv -> {
            arrancando.countDown();
            esperarSinInterrupciones(arrancado);
            return proceso.process;
        });
        doAnswer(inv -> {
            proceso.cerrar.countDown();
            return null;
        }).when(supervisor).destroyProcessForcibly(proceso.process);
        StrategyRuntimeCoordinator coordinator = coordinador();

        try {
            coordinator.ejecutarTradeEnTiempoReal(instancia(), List.of("BTCUSDT"));
            esperar(arrancando);
            coordinator.detenerEstrategia(7L);
            arrancado.countDown();

            verify(supervisor, timeout(2000).atLeastOnce()).destroyProcessForcibly(proceso.process);
            verify(colaReintentos, timeout(2000)).cleanup(7L);
            verify(supervisor, never()).enviarPayload(any(), any(), any(), any(), any());
            assertTrue(coordinator.getIdsEstrategiasActivas().isEmpty());
        } finally {
            arrancado.countDown();
            proceso.cerrar.countDown();
            coordinator.apagarSistema();
        }
    }

    @Test
    @DisplayName("El apagado no termina hasta destruir un proceso que estaba arrancando (#181)")
    void apagar_durante_el_arranque_no_deja_el_proceso_vivo() throws Exception {
        Process proceso = mock(Process.class);
        CountDownLatch arrancando = new CountDownLatch(1);
        when(supervisor.iniciarProcesoPython(any())).thenAnswer(inv -> {
            arrancando.countDown();
            try {
                new CountDownLatch(1).await(); // hasta que el apagado interrumpe
            } catch (InterruptedException e) {
                // el arranque aún tarda un poco en volver; girando, para que no lo corte otra interrupción
                long fin = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(200);
                while (System.nanoTime() < fin) {
                    Thread.onSpinWait();
                }
            }
            return proceso;
        });
        StrategyRuntimeCoordinator coordinator = coordinador();
        coordinator.ejecutarTradeEnTiempoReal(instancia(), List.of("BTCUSDT"));
        esperar(arrancando);

        coordinator.apagarSistema();

        verify(supervisor).destroyProcessForcibly(proceso);
    }

    @Test
    @DisplayName("Por muchos fallos seguidos del motor se sigue reintentando: nunca se vende ni se termina (#181)")
    void muchos_fallos_seguidos_no_liquidan() throws Exception {
        ProcesoFalso proceso = new ProcesoFalso();
        AtomicInteger intentos = new AtomicInteger();
        when(supervisor.iniciarProcesoPython(any())).thenAnswer(inv -> {
            int intento = intentos.incrementAndGet();
            if (intento == 4) {
                throw new AssertionError("un Error tampoco puede matar el hilo");
            }
            if (intento <= 8) {
                throw new IllegalStateException("el motor no arranca");
            }
            return proceso.process;
        });
        StrategyRuntimeCoordinator coordinator = coordinador();
        coordinator.acortarEsperasDeReinicio(1L, 5L);

        try {
            coordinator.ejecutarTradeEnTiempoReal(instancia(), List.of("BTCUSDT"));
            esperar(proceso.leyendo);

            assertEquals(9, intentos.get());
            assertTrue(coordinator.getIdsEstrategiasActivas().contains(7L));
            verify(paperTrading, never()).liquidar(any());
        } finally {
            proceso.cerrar.countDown();
            coordinator.apagarSistema();
        }
    }

    @Test
    @DisplayName("Un motor que se cierra solo con código 0 también se vuelve a lanzar (#181)")
    void un_motor_que_termina_solo_se_relanza() throws Exception {
        Process terminado = mock(Process.class); // exitValue() del mock: 0
        when(terminado.getInputStream()).thenReturn(InputStream.nullInputStream());
        ProcesoFalso relanzado = new ProcesoFalso();
        when(supervisor.iniciarProcesoPython(any())).thenReturn(terminado, relanzado.process);
        StrategyRuntimeCoordinator coordinator = coordinador();
        coordinator.acortarEsperasDeReinicio(1L, 5L);

        try {
            coordinator.ejecutarTradeEnTiempoReal(instancia(), List.of("BTCUSDT"));
            esperar(relanzado.leyendo);

            assertTrue(coordinator.getIdsEstrategiasActivas().contains(7L));
        } finally {
            relanzado.cerrar.countDown();
            coordinator.apagarSistema();
        }
    }

    private static final String LATIDO =
            "HEARTBEAT\t{\"type\": \"heartbeat\", \"watched_until\": {\"BTCUSDT\": 5}}\n";
    private static final String SENAL = "SIGNAL\t{\"symbol\": \"BTCUSDT\", \"action\": \"BUY\", "
            + "\"price\": 100, \"timeframe\": \"1h\", \"timestamp\": 1234567890}\n";

    /** Coordinador con el parser de verdad y un motor que escribe esas líneas y se cierra. */
    private StrategyRuntimeCoordinator coordinadorQueLee(String lineas) throws Exception {
        Process proceso = mock(Process.class);
        when(proceso.getInputStream())
                .thenReturn(new ByteArrayInputStream(lineas.getBytes(StandardCharsets.UTF_8)));
        when(supervisor.iniciarProcesoPython(any())).thenReturn(proceso);
        return new StrategyRuntimeCoordinator(supervisor, new SignalProtocolParser(), colaReintentos,
                paperTrading, mock(PythonBridgeFacade.class), mock(PosicionRepositoryPort.class), registro);
    }

    @Test
    @DisplayName("El latido y la señal procesada apuntan la hora vigilada, y el motor la recibe al arrancar (#181)")
    void apunta_la_hora_vigilada() throws Exception {
        when(registro.guardada(7L)).thenReturn(Map.of("BTCUSDT", 3L));
        StrategyRuntimeCoordinator coordinator = coordinadorQueLee(LATIDO + SENAL);

        try {
            coordinator.ejecutarTradeEnTiempoReal(instancia(), List.of("BTCUSDT"));

            verify(registro, timeout(2000)).anotarSenal(7L, "BTCUSDT");
            verify(registro).iniciar(7L, List.of("BTCUSDT"));
            verify(registro).anotar(7L, Map.of("BTCUSDT", 5L));
            verify(supervisor).enviarPayload(any(), any(), any(), any(), eq(Map.of("BTCUSDT", 3L)));

            coordinator.detenerEstrategia(7L);
            verify(registro).olvidar(7L);
        } finally {
            coordinator.apagarSistema();
        }
    }

    @Test
    @DisplayName("Al parar se olvida con la ejecución aún registrada: un start a la vez no pierde su margen (#181)")
    void olvida_antes_de_quitar_la_ejecucion() throws Exception {
        ProcesoFalso proceso = new ProcesoFalso();
        when(supervisor.iniciarProcesoPython(any())).thenReturn(proceso.process);
        StrategyRuntimeCoordinator coordinator = coordinador();
        AtomicBoolean seguiaRegistrada = new AtomicBoolean();
        doAnswer(inv -> {
            seguiaRegistrada.set(coordinator.getIdsEstrategiasActivas().contains(7L));
            return null;
        }).when(registro).olvidar(7L);

        try {
            coordinator.ejecutarTradeEnTiempoReal(instancia(), List.of("BTCUSDT"));
            esperar(proceso.leyendo);
            coordinator.detenerEstrategia(7L);

            assertTrue(seguiaRegistrada.get());
        } finally {
            proceso.cerrar.countDown();
            coordinator.apagarSistema();
        }
    }

    @Test
    @DisplayName("Una señal que falla no da la moneda por vigilada (#181)")
    void una_senal_fallida_no_apunta_la_hora() throws Exception {
        doThrow(new IllegalStateException("sin base")).when(paperTrading).onSignal(any(), any());
        StrategyRuntimeCoordinator coordinator = coordinadorQueLee(SENAL);

        try {
            coordinator.ejecutarTradeEnTiempoReal(instancia(), List.of("BTCUSDT"));

            verify(colaReintentos, timeout(2000)).enqueueFailedSignal(any(), any());
            verify(registro, never()).anotarSenal(any(), any());
        } finally {
            coordinator.apagarSistema();
        }
    }
}
