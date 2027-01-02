package com.bottrading.trading.infrastructure.bridge;

import java.time.LocalDate;
import com.bottrading.external.application.DatosExternosActualizados;
import com.bottrading.external.application.TablaExterna;
import com.bottrading.external.application.port.in.LeerDatosExternosUseCase;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import com.bottrading.shared.exceptions.PythonProcessException;
import com.bottrading.strategy.domain.InstanciaEstrategia;
import com.bottrading.trading.application.PosicionCambiada;
import com.bottrading.trading.application.port.in.ProcessSignalUseCase;
import com.bottrading.trading.application.port.out.PosicionRepositoryPort;
import com.bottrading.trading.domain.MotivoCierre;
import com.bottrading.trading.domain.Posicion;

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
                mock(RegistroVigilancia.class), datos);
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
    private final LeerDatosExternosUseCase datos = mock(LeerDatosExternosUseCase.class);

    private StrategyRuntimeCoordinator coordinador() {
        return new StrategyRuntimeCoordinator(supervisor, mock(SignalProtocolParser.class), colaReintentos,
                paperTrading, mock(PythonBridgeFacade.class), mock(PosicionRepositoryPort.class), registro, datos);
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
            verify(supervisor, never()).enviarPayload(any(), any(), any(), any(), any(), any(), any());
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
                paperTrading, mock(PythonBridgeFacade.class), mock(PosicionRepositoryPort.class), registro, datos);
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
            verify(supervisor).enviarPayload(any(), any(), any(), any(), eq(Map.of("BTCUSDT", 3L)), any(), any());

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

    private final PosicionRepositoryPort posiciones = mock(PosicionRepositoryPort.class);
    private static final PosicionCambiada AVISO = new PosicionCambiada(7L, "BTCUSDT");
    private static final Map<String, Object> ABIERTA = Map.of("stop", 95.0, "take_profit", 110.0, "side", "LONG");

    private StrategyRuntimeCoordinator coordinadorConPosiciones() {
        return new StrategyRuntimeCoordinator(supervisor, mock(SignalProtocolParser.class), colaReintentos,
                paperTrading, mock(PythonBridgeFacade.class), posiciones, registro, datos);
    }

    private static Posicion posicion() {
        Posicion p = new Posicion();
        p.setSimbolo("BTCUSDT");
        p.setStopLoss(new BigDecimal("95"));
        p.setTakeProfit(new BigDecimal("110"));
        return p;
    }

    /** Lanza la estrategia y espera a que el motor esté configurado y escribiendo. */
    private ProcesoFalso enMarcha(StrategyRuntimeCoordinator coordinator) throws Exception {
        ProcesoFalso proceso = new ProcesoFalso();
        when(supervisor.iniciarProcesoPython(any())).thenReturn(proceso.process);
        coordinator.ejecutarTradeEnTiempoReal(instancia(), List.of("BTCUSDT"));
        esperar(proceso.leyendo);
        return proceso;
    }

    @Test
    @DisplayName("El evento manda al motor lo que hay abierto; nada si no hay o ya se está vendiendo (#187)")
    void el_evento_avisa_al_motor() throws Exception {
        Posicion abierta = posicion();
        Posicion vendiendose = posicion();
        vendiendose.setOrdenSalida("orden");
        Posicion parada = posicion();
        parada.setFechaCierre(Instant.ofEpochMilli(1_800_000_000_000L));
        when(posiciones.findByInstanciaAndAbiertaTrue(any()))
                .thenReturn(List.of(abierta), List.of(abierta), List.of(), List.of(vendiendose));
        StrategyRuntimeCoordinator coordinator = coordinadorConPosiciones();

        try (AnnotationConfigApplicationContext contexto = new AnnotationConfigApplicationContext()) {
            contexto.registerBean(StrategyRuntimeCoordinator.class, () -> coordinator);
            contexto.refresh();
            ProcesoFalso proceso = enMarcha(coordinator);
            try {
                contexto.publishEvent(AVISO);
                verify(supervisor).enviarPosicion(proceso.process, "BTCUSDT", ABIERTA, null);

                when(posiciones.ultimaSalidaProtectora(any(), eq("BTCUSDT"))).thenReturn(Optional.of(parada));
                contexto.publishEvent(AVISO);
                contexto.publishEvent(AVISO);
                verify(supervisor, times(2)).enviarPosicion(proceso.process, "BTCUSDT", null, 1_800_000_000_000L);
            } finally {
                proceso.cerrar.countDown();
            }
        }
    }

    @Test
    @DisplayName("La configuración lleva las posiciones que no se están vendiendo y la última salida (#187)")
    void la_configuracion_lleva_las_ultimas_salidas() throws Exception {
        Posicion vendiendose = posicion();
        vendiendose.setOrdenSalida("orden");
        Posicion parada = posicion();
        parada.setFechaCierre(Instant.ofEpochMilli(1_800_000_000_000L));
        when(posiciones.findByInstanciaAndAbiertaTrue(any())).thenReturn(List.of(vendiendose));
        when(posiciones.ultimaSalidaProtectora(any(), eq("BTCUSDT"))).thenReturn(Optional.of(parada));
        StrategyRuntimeCoordinator coordinator = coordinadorConPosiciones();

        try {
            ProcesoFalso proceso = enMarcha(coordinator);
            verify(supervisor).enviarPayload(any(), any(), any(), eq(Map.of()), any(),
                    eq(Map.of("BTCUSDT", 1_800_000_000_000L)), any());
            proceso.cerrar.countDown();
        } finally {
            coordinator.apagarSistema();
        }
    }

    @Test
    @DisplayName("Antes de la configuración no se avisa: ya la llevará (#187)")
    void sin_configurar_no_avisa() throws Exception {
        CountDownLatch arrancando = new CountDownLatch(1);
        CountDownLatch arrancado = new CountDownLatch(1);
        when(supervisor.iniciarProcesoPython(any())).thenAnswer(inv -> {
            arrancando.countDown();
            esperarSinInterrupciones(arrancado);
            throw new IllegalStateException("fin");
        });
        StrategyRuntimeCoordinator coordinator = coordinadorConPosiciones();

        try {
            coordinator.ejecutarTradeEnTiempoReal(instancia(), List.of("BTCUSDT"));
            esperar(arrancando);
            coordinator.avisarAlMotor(AVISO);

            verify(supervisor, never()).enviarPosicion(any(), any(), any(), any());
        } finally {
            arrancado.countDown();
            coordinator.apagarSistema();
        }
    }

    @Test
    @DisplayName("Un evento que llega mientras se envía la configuración se manda después (#187)")
    void aviso_durante_la_configuracion_no_se_pierde() throws Exception {
        CountDownLatch enviando = new CountDownLatch(1);
        CountDownLatch enviar = new CountDownLatch(1);
        doAnswer(inv -> {
            enviando.countDown();
            esperarSinInterrupciones(enviar);
            return null;
        }).when(supervisor).enviarPayload(any(), any(), any(), any(), any(), any(), any());
        ProcesoFalso proceso = new ProcesoFalso();
        when(supervisor.iniciarProcesoPython(any())).thenReturn(proceso.process);
        StrategyRuntimeCoordinator coordinator = coordinadorConPosiciones();

        try {
            coordinator.ejecutarTradeEnTiempoReal(instancia(), List.of("BTCUSDT"));
            esperar(enviando);
            Thread aviso = Thread.ofPlatform().start(() -> coordinator.avisarAlMotor(AVISO));
            aviso.join(java.time.Duration.ofMillis(200));
            verify(supervisor, never()).enviarPosicion(any(), any(), any(), any());

            enviar.countDown();
            assertTrue(aviso.join(java.time.Duration.ofSeconds(5)), "el aviso no termina");

            verify(supervisor).enviarPosicion(proceso.process, "BTCUSDT", null, null);
        } finally {
            enviar.countDown();
            proceso.cerrar.countDown();
            coordinator.apagarSistema();
        }
    }

    @Test
    @DisplayName("Si la base o el envío fallan el aviso no lanza, y a una estrategia parada no se le manda (#187)")
    void un_aviso_fallido_no_lanza() throws Exception {
        StrategyRuntimeCoordinator coordinator = coordinadorConPosiciones();

        try {
            ProcesoFalso proceso = enMarcha(coordinator);
            doThrow(new PythonProcessException("tubería rota")).when(supervisor)
                    .enviarPosicion(any(), any(), any(), any());
            assertDoesNotThrow(() -> coordinator.avisarAlMotor(AVISO));
            verify(supervisor).enviarPosicion(any(), any(), any(), any());

            when(posiciones.findByInstanciaAndAbiertaTrue(any())).thenThrow(new IllegalStateException("sin base"));
            assertDoesNotThrow(() -> coordinator.avisarAlMotor(AVISO));

            coordinator.detenerEstrategia(7L);
            coordinator.avisarAlMotor(AVISO);
            verify(supervisor).enviarPosicion(any(), any(), any(), any());
            proceso.cerrar.countDown();
        } finally {
            coordinator.apagarSistema();
        }
    }

    /** Un motor en marcha al que el test va dictando lo que escribe. */
    private final class MotorDictado implements AutoCloseable {
        private final PipedOutputStream salida = new PipedOutputStream();
        private final Process process = mock(Process.class);
        private final StrategyRuntimeCoordinator coordinator;
        private int latidos;

        private MotorDictado() throws Exception {
            when(process.getInputStream()).thenReturn(new PipedInputStream(salida));
            when(supervisor.iniciarProcesoPython(any())).thenReturn(process);
            coordinator = new StrategyRuntimeCoordinator(supervisor, new SignalProtocolParser(), colaReintentos,
                    paperTrading, mock(PythonBridgeFacade.class), posiciones, registro, datos);
            coordinator.ejecutarTradeEnTiempoReal(instancia(), List.of("BTCUSDT"));
            latido(); // ya está configurado y escuchando
        }

        private void escribir(String linea) throws IOException {
            salida.write(linea.getBytes(StandardCharsets.UTF_8));
            salida.flush();
        }

        /** Escribe un latido y espera a que se haya leído; lo anterior ya está entonces atendido del todo. */
        private void latido() throws IOException {
            escribir(LATIDO);
            verify(registro, timeout(5000).times(++latidos)).anotar(7L, Map.of("BTCUSDT", 5L));
        }

        /** Dos latidos: al leer el segundo, lo que provoca el primero ha terminado. */
        private void latidoAtendido() throws IOException {
            latido();
            latido();
        }

        @Override
        public void close() throws IOException {
            coordinator.detenerEstrategia(7L);
            salida.close();
            coordinator.apagarSistema();
        }
    }

    @Test
    @DisplayName("Una compra que falla se avisa en el siguiente latido con lo que diga la base (#187)")
    void una_compra_fallida_se_avisa_en_el_latido() throws Exception {
        doThrow(new IllegalStateException("sin base")).when(paperTrading).onSignal(any(), any());
        when(posiciones.findByInstanciaAndAbiertaTrue(any())).thenReturn(List.of(posicion()));

        try (MotorDictado motor = new MotorDictado()) {
            motor.escribir(SENAL);
            motor.latidoAtendido();

            verify(supervisor).enviarPosicion(motor.process, "BTCUSDT", ABIERTA, null);
        }
    }

    @Test
    @DisplayName("Si la base no responde, el aviso se reintenta en cada latido hasta que sale, una vez (#187)")
    void un_aviso_sin_base_se_reintenta() throws Exception {
        try (MotorDictado motor = new MotorDictado()) {
            when(posiciones.findByInstanciaAndAbiertaTrue(any()))
                    .thenThrow(new IllegalStateException("sin base"))
                    .thenThrow(new IllegalStateException("sigue sin base"))
                    .thenReturn(List.of());
            motor.coordinator.avisarAlMotor(AVISO);
            motor.latidoAtendido(); // el primer reintento falla y la lectura de la salida sigue

            verify(supervisor).enviarPosicion(motor.process, "BTCUSDT", null, null);
            motor.latidoAtendido();
            verify(supervisor).enviarPosicion(any(), any(), any(), any());
        }
    }

    @Test
    @DisplayName("Una venta que falla no se avisa: sigue en la cola y avisará al salir (#187)")
    void una_venta_fallida_no_se_avisa() throws Exception {
        doThrow(new IllegalStateException("sin base")).when(paperTrading).onSignal(any(), any());

        try (MotorDictado motor = new MotorDictado()) {
            motor.escribir(SENAL.replace("BUY", "SELL"));
            motor.latidoAtendido();

            verify(colaReintentos).enqueueFailedSignal(any(), any());
            verify(supervisor, never()).enviarPosicion(any(), any(), any(), any());
        }
    }

    @ParameterizedTest
    @EnumSource(value = MotivoCierre.class, names = {"STOP", "TARGET", "SIGNAL"})
    @DisplayName("Si se está vendiendo por stop u objetivo, la salida que se avisa es la de ahora (#187)")
    void una_salida_protectora_sin_vender_ya_ha_saltado(MotivoCierre motivo) throws Exception {
        Instant anterior = Instant.now().minus(3, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MILLIS);
        Posicion antigua = posicion();
        antigua.setFechaCierre(anterior);
        Posicion vendiendose = posicion();
        vendiendose.setOrdenSalida("orden");
        vendiendose.setMotivoCierre(motivo);
        when(posiciones.ultimaSalidaProtectora(any(), eq("BTCUSDT"))).thenReturn(Optional.of(antigua));
        when(posiciones.findByInstanciaAndAbiertaTrue(any())).thenReturn(List.of(vendiendose));
        when(posiciones.findByInstanciaAndSimboloAndAbiertaTrue(any(), eq("BTCUSDT")))
                .thenReturn(Optional.of(vendiendose));
        StrategyRuntimeCoordinator coordinator = coordinadorConPosiciones();

        try {
            ProcesoFalso proceso = enMarcha(coordinator);
            coordinator.avisarAlMotor(AVISO);
            ArgumentCaptor<Long> pararonEn = ArgumentCaptor.forClass(Long.class);
            verify(supervisor).enviarPosicion(eq(proceso.process), eq("BTCUSDT"), isNull(), pararonEn.capture());
            proceso.cerrar.countDown();

            if (motivo == MotivoCierre.SIGNAL) {
                assertEquals(anterior.toEpochMilli(), pararonEn.getValue());
            } else {
                assertTrue(pararonEn.getValue() > Instant.now().minusSeconds(60).toEpochMilli(),
                        "no es la hora de ahora");
            }
        } finally {
            coordinator.apagarSistema();
        }
    }

    private static final LocalDate DESDE = LocalDate.of(2026, 12, 1);

    private static TablaExterna tabla() {
        return new TablaExterna(List.of("funding"), List.of("BTC"), List.of("2024-01-31"), List.of(0.0003), List.of(5L));
    }

    @Test
    @DisplayName("La configuración lleva todo el histórico externo de sus monedas (#192)")
    void la_configuracion_lleva_los_datos_externos() throws Exception {
        TablaExterna tabla = tabla();
        when(datos.leer(List.of("BTCUSDT"), null)).thenReturn(tabla);
        StrategyRuntimeCoordinator coordinator = coordinador();

        try {
            ProcesoFalso proceso = enMarcha(coordinator);
            verify(supervisor).enviarPayload(any(), any(), any(), any(), any(), any(), eq(tabla));
            proceso.cerrar.countDown();
        } finally {
            coordinator.apagarSistema();
        }
    }

    @Test
    @DisplayName("Tras una descarga cada motor recibe lo de sus monedas, y el fallo de uno no afecta al otro (#192)")
    void el_evento_manda_los_datos_a_cada_motor() throws Exception {
        TablaExterna deBtc = tabla();
        TablaExterna deEth = tabla();
        when(datos.leer(List.of("BTCUSDT"), DESDE)).thenReturn(deBtc);
        when(datos.leer(List.of("ETHUSDT"), DESDE)).thenReturn(deEth);
        ProcesoFalso btc = new ProcesoFalso();
        ProcesoFalso eth = new ProcesoFalso();
        when(supervisor.iniciarProcesoPython(any())).thenAnswer(inv ->
                ((InstanciaEstrategia) inv.getArgument(0)).getId() == 7L ? btc.process : eth.process);
        doThrow(new PythonProcessException("tubería rota")).when(supervisor).enviarDatosExternos(eq(btc.process), any());
        StrategyRuntimeCoordinator coordinator = coordinador();
        InstanciaEstrategia otra = instancia();
        otra.setId(8L);

        try (AnnotationConfigApplicationContext contexto = new AnnotationConfigApplicationContext()) {
            contexto.registerBean(StrategyRuntimeCoordinator.class, () -> coordinator);
            contexto.refresh();
            coordinator.ejecutarTradeEnTiempoReal(instancia(), List.of("BTCUSDT"));
            coordinator.ejecutarTradeEnTiempoReal(otra, List.of("ETHUSDT"));
            esperar(btc.leyendo);
            esperar(eth.leyendo);
            try {
                contexto.publishEvent(new DatosExternosActualizados(DESDE));

                verify(supervisor, timeout(2000)).enviarDatosExternos(btc.process, deBtc);
                verify(supervisor, timeout(2000)).enviarDatosExternos(eth.process, deEth);
            } finally {
                btc.cerrar.countDown();
                eth.cerrar.countDown();
            }
        }
    }

    @Test
    @DisplayName("Un motor que no lee su stdin no retiene a quien avisa de la descarga (#192)")
    void un_motor_atascado_no_retiene_la_descarga() throws Exception {
        CountDownLatch enviando = new CountDownLatch(1);
        CountDownLatch soltar = new CountDownLatch(1);
        doAnswer(inv -> {
            enviando.countDown();
            esperarSinInterrupciones(soltar);
            return null;
        }).when(supervisor).enviarDatosExternos(any(), any());
        StrategyRuntimeCoordinator coordinator = coordinador();

        try {
            ProcesoFalso proceso = enMarcha(coordinator);
            Thread descarga = Thread.ofPlatform().start(
                    () -> coordinator.enviarDatosExternos(new DatosExternosActualizados(DESDE)));

            assertTrue(descarga.join(java.time.Duration.ofSeconds(2)), "la descarga se ha quedado esperando");
            esperar(enviando);
            proceso.cerrar.countDown();
        } finally {
            soltar.countDown();
            coordinator.apagarSistema();
        }
    }

    @Test
    @DisplayName("Si la configuración se atasca, el watchdog de arranque mata el proceso (#192)")
    void una_configuracion_atascada_se_corta() throws Exception {
        CountDownLatch muerto = new CountDownLatch(1);
        Process proceso = mock(Process.class);
        when(proceso.isAlive()).thenReturn(true);
        when(proceso.getInputStream()).thenReturn(InputStream.nullInputStream());
        when(supervisor.iniciarProcesoPython(any())).thenReturn(proceso);
        doAnswer(inv -> {
            esperarSinInterrupciones(muerto);
            throw new PythonProcessException("tubería rota");
        }).when(supervisor).enviarPayload(any(), any(), any(), any(), any(), any(), any());
        doAnswer(inv -> {
            muerto.countDown();
            return null;
        }).when(supervisor).destroyProcessForcibly(proceso);
        StrategyRuntimeCoordinator coordinator = coordinador();
        coordinator.acortarPlazoDeArranque(100);

        try {
            coordinator.ejecutarTradeEnTiempoReal(instancia(), List.of("BTCUSDT"));

            assertTrue(muerto.await(5, TimeUnit.SECONDS), "nadie ha matado el proceso atascado");
        } finally {
            muerto.countDown();
            coordinator.apagarSistema();
        }
    }

    @Test
    @DisplayName("El latido apunta las series que faltan; sin la clave, ninguna (#192)")
    void el_latido_apunta_lo_que_falta() throws Exception {
        StrategyRuntimeCoordinator coordinator = coordinadorQueLee(
                "HEARTBEAT\t{\"type\": \"heartbeat\", \"sin_externos\": [\"funding\"]}\n" + LATIDO);

        try {
            coordinator.ejecutarTradeEnTiempoReal(instancia(), List.of("BTCUSDT"));

            verify(registro, timeout(2000)).anotarSinExternos(7L, List.of("funding"));
            verify(registro, timeout(2000)).anotarSinExternos(7L, List.of());
        } finally {
            coordinator.apagarSistema();
        }
    }
}
