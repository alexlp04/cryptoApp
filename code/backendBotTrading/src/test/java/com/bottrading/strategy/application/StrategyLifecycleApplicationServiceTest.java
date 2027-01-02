package com.bottrading.strategy.application;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import com.bottrading.shared.domain.ExchangeSimulado;
import com.bottrading.strategy.application.port.out.InstanciaEstrategiaRepositoryPort;
import com.bottrading.strategy.domain.EstadoEstrategia;
import com.bottrading.strategy.domain.InstanciaEstrategia;
import com.bottrading.trading.application.port.in.AccountingUseCase;
import com.bottrading.trading.application.port.in.ProcessSignalUseCase;
import com.bottrading.trading.infrastructure.bridge.StrategyRuntimeCoordinator;

import lombok.extern.slf4j.Slf4j;

@Slf4j
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class StrategyLifecycleApplicationServiceTest {

    @Mock
    private InstanciaEstrategiaRepositoryPort instanciaRepo;

    @Mock
    private AccountingUseCase accountingService;

    @Mock
    private com.bottrading.strategy.application.port.out.ComprobarDatosExternosPort datosExternos;

    @Mock
    private ProcessSignalUseCase paperTradingService;

    @Mock
    private StrategyRuntimeCoordinator runtimeCoordinator;

    @Mock
    private com.bottrading.trading.application.port.in.RealModeUseCase modoReal;

    private final org.springframework.transaction.PlatformTransactionManager gestor =
            org.mockito.Mockito.mock(org.springframework.transaction.PlatformTransactionManager.class);

    /** Template real sobre un gestor de transacciones inerte: ejecuta los callbacks sin BBDD. */
    @org.mockito.Spy
    private org.springframework.transaction.support.TransactionTemplate tx =
            new org.springframework.transaction.support.TransactionTemplate(gestor);

    @InjectMocks
    private StrategyLifecycleApplicationService lifecycleService;

    // ─────────────────────────────────────────────────────────────────────────
    // HELPERS
    // ─────────────────────────────────────────────────────────────────────────
    private InstanciaEstrategia crearInstanciaTest(Long id, EstadoEstrategia estado) {
        InstanciaEstrategia inst = InstanciaEstrategia.inicializar(
                "RSISMAStrategy", "modelo-test", "1h",
                List.of("BTCUSDT"), false, 1L,
                new BigDecimal("0.01"), new BigDecimal("100"));
        inst.setId(id);
        inst.setEstado(estado);
        inst.setWalletAsociada(1L);
        return inst;
    }

    /** Configura el mock de save para retornar la misma instancia con id asignado. */
    @BeforeEach
    void configurarSaveDefault() {
        when(instanciaRepo.save(any(InstanciaEstrategia.class))).thenAnswer(inv -> {
            InstanciaEstrategia inst = inv.getArgument(0);
            if (inst.getId() == null) {
                inst.setId(42L);
            }
            return inst;
        });
    }

    // ─────────────────────────────────────────────────────────────────────────
    // CONSTRUCCIÓN
    // ─────────────────────────────────────────────────────────────────────────
    @Nested
    @DisplayName("CONSTRUCCIÓN: Instanciación del servicio")
    class ConstructionTests {

        @Test
        @DisplayName("✓ La instancia no debe ser nula con las dependencias inyectadas")
        void should_create_non_null_instance() {
            assertThat(lifecycleService, is(notNullValue()));
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // crearYActivarEstrategia()
    // ─────────────────────────────────────────────────────────────────────────
    @Nested
    @DisplayName("crearYActivarEstrategia() — Creación y activación financiera")
    class CrearYActivarTests {

        @Test
        @DisplayName("✓ Debe guardar la instancia y activar en contabilidad")
        void should_save_instance_and_activate_accounting() {
            doReturn(crearInstanciaTest(42L, EstadoEstrategia.CREADA))
                    .when(accountingService).activateStrategy(anyLong(), anyLong(), any());

            InstanciaEstrategia result = lifecycleService.crearYActivarEstrategia(
                    "RSISMAStrategy", "modelo", "1h", List.of("BTCUSDT"),
                    false, 1L, new BigDecimal("0.01"), new BigDecimal("100"), 5L, ExchangeSimulado.BIT2ME);

            verify(instanciaRepo, times(1)).save(any(InstanciaEstrategia.class));
            verify(accountingService, times(1)).activateStrategy(eq(1L), eq(42L), any(BigDecimal.class));
            assertThat(result, is(notNullValue()));
        }

        @Test
        @DisplayName("✓ Debe retornar la instancia persistida con id asignado")
        void should_return_persisted_instance_with_id() {
            doReturn(crearInstanciaTest(42L, EstadoEstrategia.CREADA))
                    .when(accountingService).activateStrategy(anyLong(), anyLong(), any());

            InstanciaEstrategia result = lifecycleService.crearYActivarEstrategia(
                    "RSISMAStrategy", "modelo", "1h", List.of("BTCUSDT"),
                    false, 1L, new BigDecimal("0.01"), new BigDecimal("100"), 5L, ExchangeSimulado.BIT2ME);

            assertThat(result.getId(), is(42L));
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // iniciarTradeRT()
    // ─────────────────────────────────────────────────────────────────────────
    @Nested
    @DisplayName("iniciarTradeRT() — Inicio de nueva estrategia en tiempo real")
    class IniciarTradeRtTests {

        @Test
        @DisplayName("✓ Debe crear la instancia y lanzar proceso Python via runtimeCoordinator")
        void should_create_instance_and_launch_rt_process() {
            doReturn(crearInstanciaTest(42L, EstadoEstrategia.ACTIVA))
                    .when(accountingService).activateStrategy(anyLong(), anyLong(), any());

            lifecycleService.iniciarTradeRT(
                    "RSISMAStrategy", "modelo", "1h", List.of("BTCUSDT"),
                    false, 1L, new BigDecimal("0.01"), new BigDecimal("100"), 5L, ExchangeSimulado.BIT2ME);

            verify(instanciaRepo, times(1)).save(any(InstanciaEstrategia.class));
            verify(accountingService, times(1)).activateStrategy(anyLong(), anyLong(), any());
            verify(runtimeCoordinator, times(1)).ejecutarTradeEnTiempoReal(
                    any(InstanciaEstrategia.class), any(List.class));
        }

        @Test
        @DisplayName("✓ El alta va en READ_COMMITTED: ve las estrategias que otra petición acaba de confirmar")
        void creation_runs_in_read_committed() {
            lifecycleService.iniciarTradeRT("S", null, "1h", List.of("BTCUSDT"), false, 1L,
                    new BigDecimal("0.01"), new BigDecimal("100"), 5L, ExchangeSimulado.BIT2ME);

            verify(gestor).getTransaction(org.mockito.ArgumentMatchers.argThat(d -> d.getIsolationLevel()
                    == org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED));
        }

        @Test
        @DisplayName("✓ Debe pasar la lista de coins al runtimeCoordinator")
        void should_pass_coin_list_to_runtimeCoordinator() {
            List<String> coins = List.of("BTCUSDT", "ETHUSDT");
            doReturn(crearInstanciaTest(42L, EstadoEstrategia.ACTIVA))
                    .when(accountingService).activateStrategy(anyLong(), anyLong(), any());

            lifecycleService.iniciarTradeRT(
                    "RSISMAStrategy", "modelo", "1h", coins,
                    false, 1L, new BigDecimal("0.01"), new BigDecimal("100"), 5L, ExchangeSimulado.BIT2ME);

            verify(runtimeCoordinator, times(1)).ejecutarTradeEnTiempoReal(
                    any(InstanciaEstrategia.class), eq(coins));
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // iniciarEstrategiaDetenida()
    // ─────────────────────────────────────────────────────────────────────────
    @Nested
    @DisplayName("iniciarEstrategiaDetenida() — Reanudación de estrategia pausada")
    class IniciarDetenidasTests {

        @Test
        @DisplayName("✓ Debe cambiar estado a ACTIVA, guardar y lanzar proceso")
        void should_set_activa_save_and_launch_when_detenida() {
            InstanciaEstrategia inst = crearInstanciaTest(10L, EstadoEstrategia.DETENIDA);
            doReturn(Optional.of(inst)).when(instanciaRepo).findByIdWithLock(10L);

            lifecycleService.iniciarEstrategiaDetenida(10L);

            assertThat(inst.getEstado(), is(EstadoEstrategia.ACTIVA));
            verify(instanciaRepo, times(1)).save(inst);
            verify(runtimeCoordinator, times(1)).ejecutarTradeEnTiempoReal(
                    eq(inst), any(List.class));
        }

        @Test
        @DisplayName("✓ Falla cuando la instancia no existe")
        void should_fail_when_instance_not_found() {
            doReturn(Optional.empty()).when(instanciaRepo).findByIdWithLock(anyLong());

            org.junit.jupiter.api.Assertions.assertThrows(com.bottrading.shared.exceptions.ValidationException.class,
                    () -> lifecycleService.iniciarEstrategiaDetenida(99L));

            verify(instanciaRepo, never()).save(any());
            verify(runtimeCoordinator, never()).ejecutarTradeEnTiempoReal(any(), any());
        }

        @Test
        @DisplayName("✓ No debe hacer nada cuando la instancia está en estado ACTIVA")
        void should_do_nothing_when_state_is_not_detenida_activa() {
            // ACTIVA con el runtime vivo: no es huérfana, no hay nada que reanudar
            InstanciaEstrategia inst = crearInstanciaTest(5L, EstadoEstrategia.ACTIVA);
            doReturn(Optional.of(inst)).when(instanciaRepo).findByIdWithLock(5L);
            doReturn(java.util.Set.of(5L)).when(runtimeCoordinator).getIdsEstrategiasActivas();

            lifecycleService.iniciarEstrategiaDetenida(5L);

            verify(instanciaRepo, never()).save(any());
            verify(runtimeCoordinator, never()).ejecutarTradeEnTiempoReal(any(), any());
        }

        @Test
        @DisplayName("✓ Falla cuando está TERMINADA: antes la consola decía que se había iniciado (#180)")
        void should_fail_when_state_is_terminada() {
            InstanciaEstrategia inst = crearInstanciaTest(7L, EstadoEstrategia.TERMINADA);
            doReturn(Optional.of(inst)).when(instanciaRepo).findByIdWithLock(7L);

            org.junit.jupiter.api.Assertions.assertThrows(com.bottrading.shared.exceptions.ValidationException.class,
                    () -> lifecycleService.iniciarEstrategiaDetenida(7L));

            verify(instanciaRepo, never()).save(any());
            verify(runtimeCoordinator, never()).ejecutarTradeEnTiempoReal(any(), any());
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // iniciarTodasDetenidas()
    // ─────────────────────────────────────────────────────────────────────────
    @Nested
    @DisplayName("iniciarTodasDetenidas() — Reanudar todas las pausadas")
    class IniciarTodasDetenidasTests {

        @Test
        @DisplayName("✓ Debe reanudar cada instancia detenida encontrada")
        void should_resume_each_detenida_instance() {
            InstanciaEstrategia inst1 = crearInstanciaTest(1L, EstadoEstrategia.DETENIDA);
            InstanciaEstrategia inst2 = crearInstanciaTest(2L, EstadoEstrategia.DETENIDA);
            doReturn(List.of(inst1, inst2))
                    .when(instanciaRepo).findByEstado(EstadoEstrategia.DETENIDA);
            doReturn(Optional.of(inst1)).when(instanciaRepo).findByIdWithLock(1L);
            doReturn(Optional.of(inst2)).when(instanciaRepo).findByIdWithLock(2L);

            lifecycleService.iniciarTodasDetenidas();

            verify(instanciaRepo, times(2)).save(any(InstanciaEstrategia.class));
            verify(runtimeCoordinator, times(2)).ejecutarTradeEnTiempoReal(any(), any());
        }

        @Test
        @DisplayName("✓ No debe hacer nada cuando no hay instancias detenidas")
        void should_do_nothing_when_no_detenidas() {
            doReturn(List.of()).when(instanciaRepo).findByEstado(EstadoEstrategia.DETENIDA);

            lifecycleService.iniciarTodasDetenidas();

            verify(instanciaRepo, never()).save(any());
            verify(runtimeCoordinator, never()).ejecutarTradeEnTiempoReal(any(), any());
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // detenerEstrategia()
    // ─────────────────────────────────────────────────────────────────────────
    @Nested
    @DisplayName("detenerEstrategia() — Pausar estrategia activa")
    class DetenerEstrategiaTests {

        @Test
        @DisplayName("✓ Debe detener proceso Python y cambiar estado a DETENIDA")
        void should_stop_python_process_and_set_detenida() {
            InstanciaEstrategia inst = crearInstanciaTest(20L, EstadoEstrategia.ACTIVA);
            doReturn(Optional.of(inst)).when(instanciaRepo).findByIdWithLock(20L);

            lifecycleService.detenerEstrategia(20L);

            verify(runtimeCoordinator, times(1)).detenerEstrategia(20L);
            assertThat(inst.getEstado(), is(EstadoEstrategia.DETENIDA));
            verify(instanciaRepo, times(1)).save(inst);
        }

        @Test
        @DisplayName("✓ No debe guardar si la instancia no está en estado ACTIVA")
        void should_not_save_when_not_activa() {
            InstanciaEstrategia inst = crearInstanciaTest(20L, EstadoEstrategia.DETENIDA);
            doReturn(Optional.of(inst)).when(instanciaRepo).findByIdWithLock(20L);

            lifecycleService.detenerEstrategia(20L);

            verify(runtimeCoordinator, times(1)).detenerEstrategia(20L);
            verify(instanciaRepo, never()).save(any());
        }

        @Test
        @DisplayName("✓ No debe guardar si la instancia no existe con lock")
        void should_not_save_when_instance_not_found_with_lock() {
            doReturn(Optional.empty()).when(instanciaRepo).findByIdWithLock(anyLong());

            lifecycleService.detenerEstrategia(99L);

            verify(runtimeCoordinator, times(1)).detenerEstrategia(99L);
            verify(instanciaRepo, never()).save(any());
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // detenerTodas()
    // ─────────────────────────────────────────────────────────────────────────
    @Nested
    @DisplayName("detenerTodas() — Pausar todas las estrategias activas")
    class DetenerTodasTests {

        @Test
        @DisplayName("✓ Debe detener cada estrategia activa retornada por runtimeCoordinator")
        void should_stop_each_active_strategy() {
            InstanciaEstrategia inst1 = crearInstanciaTest(1L, EstadoEstrategia.ACTIVA);
            InstanciaEstrategia inst2 = crearInstanciaTest(2L, EstadoEstrategia.ACTIVA);
            doReturn(Set.of(1L, 2L)).when(runtimeCoordinator).getIdsEstrategiasActivas();
            doReturn(Optional.of(inst1)).when(instanciaRepo).findByIdWithLock(1L);
            doReturn(Optional.of(inst2)).when(instanciaRepo).findByIdWithLock(2L);

            lifecycleService.detenerTodas();

            verify(runtimeCoordinator, times(1)).detenerEstrategia(1L);
            verify(runtimeCoordinator, times(1)).detenerEstrategia(2L);
            verify(instanciaRepo, times(2)).save(any(InstanciaEstrategia.class));
        }

        @Test
        @DisplayName("✓ No debe hacer nada cuando no hay estrategias activas")
        void should_do_nothing_when_no_active_strategies() {
            doReturn(Set.of()).when(runtimeCoordinator).getIdsEstrategiasActivas();

            lifecycleService.detenerTodas();

            verify(runtimeCoordinator, never()).detenerEstrategia(anyLong());
            verify(instanciaRepo, never()).save(any());
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // terminarEstrategia()
    // ─────────────────────────────────────────────────────────────────────────
    @Nested
    @DisplayName("terminarEstrategia() — Liquidar y cerrar estrategia")
    class TerminarEstrategiaTests {

        @Test
        @DisplayName("✓ Liquida y detiene el proceso")
        void should_liquidate_and_stop_process() {
            lifecycleService.terminarEstrategia(30L);

            verify(paperTradingService).liquidar(30L);
            verify(runtimeCoordinator).detenerEstrategia(30L);
        }

        @Test
        @DisplayName("✓ Una estrategia real se pausa antes de liquidar, para que no compre mientras vende (#179)")
        void real_is_paused_before_selling() {
            InstanciaEstrategia real = crearInstanciaTest(30L, EstadoEstrategia.ACTIVA);
            real.setEsReal(true);
            when(instanciaRepo.findById(30L)).thenReturn(Optional.of(real));
            when(instanciaRepo.findByIdWithLock(30L)).thenReturn(Optional.of(real));
            doThrow(new IllegalStateException("aún se está vendiendo")).when(paperTradingService).liquidar(30L);

            org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                    () -> lifecycleService.terminarEstrategia(30L));

            assertThat(real.getEstado(), is(EstadoEstrategia.DETENIDA));
            assertThat(real.isReanudarAlArrancar(), is(false));
            org.mockito.InOrder order = org.mockito.Mockito.inOrder(runtimeCoordinator, paperTradingService);
            order.verify(runtimeCoordinator).detenerEstrategia(30L);
            order.verify(paperTradingService).liquidar(30L);
        }

        @Test
        @DisplayName("✓ Si no se puede liquidar (sin precio) el proceso sigue vigilando los stops (#174)")
        void should_keep_process_when_liquidation_fails() {
            doThrow(new com.bottrading.shared.exceptions.DataFetchException("sin red"))
                    .when(paperTradingService).liquidar(30L);

            org.junit.jupiter.api.Assertions.assertThrows(com.bottrading.shared.exceptions.DataFetchException.class,
                    () -> lifecycleService.terminarEstrategia(30L));

            verify(runtimeCoordinator, never()).detenerEstrategia(anyLong());
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // terminarTodas()
    // ─────────────────────────────────────────────────────────────────────────
    @Nested
    @DisplayName("terminarTodas() — Liquidar todas las estrategias activas")
    class TerminarTodasTests {

        @Test
        @DisplayName("✓ Debe terminar cada estrategia activa retornada por runtimeCoordinator")
        void should_terminate_each_active_strategy() {
            InstanciaEstrategia inst1 = crearInstanciaTest(1L, EstadoEstrategia.ACTIVA);
            InstanciaEstrategia inst2 = crearInstanciaTest(2L, EstadoEstrategia.ACTIVA);
            doReturn(Set.of(1L, 2L)).when(runtimeCoordinator).getIdsEstrategiasActivas();
            doReturn(Optional.of(inst1)).when(instanciaRepo).findByIdWithLock(1L);
            doReturn(Optional.of(inst2)).when(instanciaRepo).findByIdWithLock(2L);

            lifecycleService.terminarTodas();

            verify(runtimeCoordinator, times(1)).detenerEstrategia(1L);
            verify(runtimeCoordinator, times(1)).detenerEstrategia(2L);
            verify(paperTradingService, times(2)).liquidar(anyLong());
        }

        @Test
        @DisplayName("✓ No debe hacer nada cuando no hay estrategias activas")
        void should_do_nothing_when_no_active_strategies() {
            doReturn(Set.of()).when(runtimeCoordinator).getIdsEstrategiasActivas();

            lifecycleService.terminarTodas();

            verify(runtimeCoordinator, never()).detenerEstrategia(anyLong());
            verify(paperTradingService, never()).liquidar(anyLong());
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // CONTRATO DE PUERTOS
    // ─────────────────────────────────────────────────────────────────────────
    @Nested
    @DisplayName("Contrato de interfaz StrategyLifecycleUseCase")
    class ContratoPuertoEntradaTests {

        @Test
        @DisplayName("✓ StrategyLifecycleApplicationService debe implementar StrategyLifecycleUseCase")
        void should_implement_strategyLifecycleUseCase() {
            assertThat(lifecycleService instanceof
                    com.bottrading.strategy.application.port.in.StrategyLifecycleUseCase,
                    is(true));
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Operación 24/7: transacciones, huérfanas y reconciliación (#114 #115 #82)
    // ─────────────────────────────────────────────────────────────────────────
    @Nested
    @DisplayName("Operación 24/7")
    class Operacion247Tests {

        @Test
        @DisplayName("✓ Si la activación contable falla no se lanza el proceso (y la TX revierte la fila CREADA)")
        void failed_activation_does_not_launch_runtime() {
            doThrow(new com.bottrading.shared.exceptions.ValidationException("Fondos insuficientes"))
                    .when(accountingService).activateStrategy(anyLong(), anyLong(), any());

            org.junit.jupiter.api.Assertions.assertThrows(com.bottrading.shared.exceptions.ValidationException.class,
                    () -> lifecycleService.iniciarTradeRT("S", "m", "1h", List.of("BTCUSDT"), false, 1L,
                            new BigDecimal("0.01"), new BigDecimal("100"), 5L, ExchangeSimulado.BIT2ME));

            // creación y activación van en una sola transacción, que se deshace
            verify(gestor, times(1)).getTransaction(any());
            verify(gestor).rollback(any());
            verify(runtimeCoordinator, never()).ejecutarTradeEnTiempoReal(any(), any());
        }

        @Test
        @DisplayName("✓ Una ACTIVA sin runtime vivo (huérfana) se puede reanudar")
        void orphan_activa_can_be_resumed() {
            InstanciaEstrategia inst = crearInstanciaTest(10L, EstadoEstrategia.ACTIVA);
            doReturn(Optional.of(inst)).when(instanciaRepo).findByIdWithLock(10L);
            doReturn(java.util.Set.of()).when(runtimeCoordinator).getIdsEstrategiasActivas();

            lifecycleService.iniciarEstrategiaDetenida(10L);

            verify(runtimeCoordinator).ejecutarTradeEnTiempoReal(eq(inst), any());
        }

        @Test
        @DisplayName("✓ Una ACTIVA con runtime vivo no se lanza dos veces")
        void live_activa_is_not_launched_twice() {
            InstanciaEstrategia inst = crearInstanciaTest(10L, EstadoEstrategia.ACTIVA);
            doReturn(Optional.of(inst)).when(instanciaRepo).findByIdWithLock(10L);
            doReturn(java.util.Set.of(10L)).when(runtimeCoordinator).getIdsEstrategiasActivas();

            lifecycleService.iniciarEstrategiaDetenida(10L);

            verify(runtimeCoordinator, never()).ejecutarTradeEnTiempoReal(any(), any());
        }

        @Test
        @DisplayName("✓ Si el runtime no arranca la estrategia vuelve a DETENIDA")
        void launch_failure_reverts_to_detenida() {
            InstanciaEstrategia inst = crearInstanciaTest(10L, EstadoEstrategia.DETENIDA);
            doReturn(Optional.of(inst)).when(instanciaRepo).findByIdWithLock(10L);
            doThrow(new IllegalStateException("sin python")).when(runtimeCoordinator)
                    .ejecutarTradeEnTiempoReal(any(), any());

            org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                    () -> lifecycleService.iniciarEstrategiaDetenida(10L));

            assertThat(inst.getEstado(), is(EstadoEstrategia.DETENIDA));
        }

        @Test
        @DisplayName("✓ detenerTodas también para las ACTIVA que solo existen en la BBDD")
        void detenerTodas_includes_db_only_active_instances() {
            InstanciaEstrategia huerfana = crearInstanciaTest(16L, EstadoEstrategia.ACTIVA);
            doReturn(java.util.Set.of()).when(runtimeCoordinator).getIdsEstrategiasActivas();
            doReturn(List.of(huerfana)).when(instanciaRepo).findByEstado(EstadoEstrategia.ACTIVA);
            doReturn(Optional.of(huerfana)).when(instanciaRepo).findByIdWithLock(16L);

            lifecycleService.detenerTodas();

            assertThat(huerfana.getEstado(), is(EstadoEstrategia.DETENIDA));
            verify(runtimeCoordinator).detenerEstrategia(16L);
        }

        @Test
        @DisplayName("✓ terminarEstrategia liquida primero y destruye el proceso después")
        void terminar_closes_accounting_before_destroying_process() {
            InstanciaEstrategia inst = crearInstanciaTest(10L, EstadoEstrategia.ACTIVA);
            doReturn(Optional.of(inst)).when(instanciaRepo).findByIdWithLock(10L);

            lifecycleService.terminarEstrategia(10L);

            org.mockito.InOrder order = org.mockito.Mockito.inOrder(paperTradingService, runtimeCoordinator);
            order.verify(paperTradingService).liquidar(10L);
            order.verify(runtimeCoordinator).detenerEstrategia(10L);
        }

        @Test
        @DisplayName("✓ Al arrancar las ACTIVA sin proceso pasan a DETENIDA y las vivas se respetan")
        void reconcile_marks_orphans_detenida() {
            InstanciaEstrategia huerfana = crearInstanciaTest(16L, EstadoEstrategia.ACTIVA);
            InstanciaEstrategia viva = crearInstanciaTest(17L, EstadoEstrategia.ACTIVA);
            doReturn(java.util.Set.of(17L)).when(runtimeCoordinator).getIdsEstrategiasActivas();
            doReturn(List.of(huerfana, viva)).when(instanciaRepo).findByEstado(EstadoEstrategia.ACTIVA);
            doReturn(Optional.of(huerfana)).when(instanciaRepo).findByIdWithLock(16L);

            lifecycleService.reconciliarEstadoConRuntime();

            assertThat(huerfana.getEstado(), is(EstadoEstrategia.DETENIDA));
            assertThat(viva.getEstado(), is(EstadoEstrategia.ACTIVA));
        }
    }

    @Nested
    @DisplayName("Ganchos de arranque y apagado")
    class HooksTests {

        @Test
        @DisplayName("✓ Apagar PAUSA las estrategias (no las liquida) y arrancar reconcilia")
        void shutdown_pauses_and_startup_reconciles() {
            com.bottrading.strategy.application.port.in.StrategyLifecycleUseCase useCase =
                    org.mockito.Mockito.mock(com.bottrading.strategy.application.port.in.StrategyLifecycleUseCase.class);
            StrategyLifecycleHooks hooks = new StrategyLifecycleHooks(useCase, false);

            hooks.alArrancar();
            hooks.alApagar();

            verify(useCase).reconciliarEstadoConRuntime();
            verify(useCase).pausarPorApagado();
            verify(useCase, never()).terminarTodas();
        }
    }

    @Test
    @DisplayName("Un stop que llega mientras se prepara el arranque deja la estrategia parada y sin proceso")
    void stop_during_start_leaves_no_process() {
        InstanciaEstrategia inst = crearInstanciaTest(10L, EstadoEstrategia.DETENIDA);
        doReturn(Optional.of(inst)).when(instanciaRepo).findByIdWithLock(10L);
        doReturn(Optional.of(inst)).when(instanciaRepo).findById(10L);
        org.mockito.Mockito.doAnswer(inv -> {
            lifecycleService.detenerEstrategia(10L);
            return null;
        }).when(modoReal).prepararArranque(10L);

        lifecycleService.iniciarEstrategiaDetenida(10L);

        assertThat(inst.getEstado(), is(EstadoEstrategia.DETENIDA));
        org.mockito.InOrder orden = org.mockito.Mockito.inOrder(runtimeCoordinator);
        orden.verify(runtimeCoordinator).ejecutarTradeEnTiempoReal(eq(inst), any());
        orden.verify(runtimeCoordinator).detenerEstrategia(10L);
    }

    // ─────────────────────────────────────────────────────────────────────────
    // DUEÑO DE LA ESTRATEGIA (#112)
    // ─────────────────────────────────────────────────────────────────────────
    @Nested
    @DisplayName("Dueño de la estrategia (#112)")
    class DuenoTests {

        private InstanciaEstrategia deUsuario(Long id, Long usuarioId) {
            InstanciaEstrategia i = crearInstanciaTest(id, EstadoEstrategia.ACTIVA);
            i.setUsuarioId(usuarioId);
            return i;
        }

        @Test
        @DisplayName("✓ La estrategia nueva queda a nombre del usuario que la crea")
        void new_strategy_belongs_to_creator() {
            doReturn(crearInstanciaTest(42L, EstadoEstrategia.CREADA))
                    .when(accountingService).activateStrategy(anyLong(), anyLong(), any());

            lifecycleService.iniciarTradeRT("S", null, "1h", List.of("BTCUSDT"), false, 1L,
                    new BigDecimal("0.01"), new BigDecimal("100"), 5L, ExchangeSimulado.BIT2ME);

            org.mockito.ArgumentCaptor<InstanciaEstrategia> captor =
                    org.mockito.ArgumentCaptor.forClass(InstanciaEstrategia.class);
            verify(runtimeCoordinator).ejecutarTradeEnTiempoReal(captor.capture(), any());
            org.junit.jupiter.api.Assertions.assertEquals(5L, captor.getValue().getUsuarioId());
        }

        @Test
        @DisplayName("✓ term -all incluye las pausadas, y una que falla no impide terminar las demás (#180)")
        void terminate_all_continues_after_a_failure() {
            InstanciaEstrategia activa = crearInstanciaTest(1L, EstadoEstrategia.ACTIVA);
            InstanciaEstrategia pausada = crearInstanciaTest(2L, EstadoEstrategia.DETENIDA);
            doReturn(List.of(activa)).when(instanciaRepo).findByUsuarioIdAndEstado(5L, EstadoEstrategia.ACTIVA);
            doReturn(List.of(pausada)).when(instanciaRepo).findByUsuarioIdAndEstado(5L, EstadoEstrategia.DETENIDA);
            doThrow(new IllegalStateException("sin precio")).when(paperTradingService).liquidar(1L);

            RuntimeException e = org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class,
                    () -> lifecycleService.terminarTodas(5L));

            assertThat(e.getMessage(), org.hamcrest.Matchers.containsString("1 (sin precio)"));
            verify(paperTradingService).liquidar(2L);
        }

        @Test
        @DisplayName("✓ start -all: una que no arranca no impide arrancar las demás (#180)")
        void start_all_continues_after_a_failure() {
            InstanciaEstrategia mala = crearInstanciaTest(1L, EstadoEstrategia.DETENIDA);
            InstanciaEstrategia buena = crearInstanciaTest(2L, EstadoEstrategia.DETENIDA);
            doReturn(List.of(mala, buena)).when(instanciaRepo).findByUsuarioIdAndEstado(5L, EstadoEstrategia.DETENIDA);
            doReturn(Optional.of(mala)).when(instanciaRepo).findByIdWithLock(1L);
            doReturn(Optional.of(buena)).when(instanciaRepo).findByIdWithLock(2L);
            doThrow(new IllegalStateException("sin python")).when(runtimeCoordinator)
                    .ejecutarTradeEnTiempoReal(eq(mala), any());

            org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class,
                    () -> lifecycleService.iniciarTodasDetenidas(5L));

            verify(runtimeCoordinator).ejecutarTradeEnTiempoReal(eq(buena), any());
        }

        @Test
        @DisplayName("✓ Otro usuario no puede parar, reanudar ni liquidar la estrategia")
        void other_user_cannot_touch_it() {
            doReturn(Optional.of(deUsuario(7L, 5L))).when(instanciaRepo).findById(7L);

            for (org.junit.jupiter.api.function.Executable op : new org.junit.jupiter.api.function.Executable[] {
                    () -> lifecycleService.detenerEstrategia(7L, 6L),
                    () -> lifecycleService.iniciarEstrategiaDetenida(7L, 6L),
                    () -> lifecycleService.terminarEstrategia(7L, 6L)}) {
                org.junit.jupiter.api.Assertions.assertThrows(
                        com.bottrading.shared.exceptions.ValidationException.class, op);
            }
            verify(paperTradingService, never()).liquidar(anyLong());
            verify(runtimeCoordinator, never()).detenerEstrategia(anyLong());
        }

        @Test
        @DisplayName("✓ Una estrategia que no existe da el mismo error que una ajena")
        void missing_strategy_looks_like_foreign_one() {
            doReturn(Optional.empty()).when(instanciaRepo).findById(99L);

            org.junit.jupiter.api.Assertions.assertThrows(
                    com.bottrading.shared.exceptions.ValidationException.class,
                    () -> lifecycleService.terminarEstrategia(99L, 5L));
        }

        @Test
        @DisplayName("✓ El dueño sí puede pararla")
        void owner_can_stop_it() {
            doReturn(Optional.of(deUsuario(7L, 5L))).when(instanciaRepo).findById(7L);
            doReturn(Optional.of(deUsuario(7L, 5L))).when(instanciaRepo).findByIdWithLock(7L);

            lifecycleService.detenerEstrategia(7L, 5L);

            verify(runtimeCoordinator).detenerEstrategia(7L);
        }

        @Test
        @DisplayName("✓ stop -all solo para las estrategias activas del usuario")
        void stop_all_only_touches_own_strategies() {
            doReturn(List.of(deUsuario(7L, 5L)))
                    .when(instanciaRepo).findByUsuarioIdAndEstado(5L, EstadoEstrategia.ACTIVA);
            doReturn(Optional.of(deUsuario(7L, 5L))).when(instanciaRepo).findByIdWithLock(7L);

            lifecycleService.detenerTodas(5L);

            verify(runtimeCoordinator).detenerEstrategia(7L);
            verify(runtimeCoordinator, never()).detenerEstrategia(8L);
        }
    }

    @Test
    @DisplayName("✓ Una estrategia real no se crea si el modo real no lo permite (está apagado por defecto)")
    void real_strategies_are_refused() {
        doThrow(new com.bottrading.shared.exceptions.ValidationException("apagado")).when(modoReal)
                .validarAlta(any(), any());
        org.junit.jupiter.api.Assertions.assertThrows(com.bottrading.shared.exceptions.ValidationException.class,
                () -> lifecycleService.iniciarTradeRT("S", null, "1h", List.of("BTCUSDT"), true, 1L,
                        new BigDecimal("0.01"), new BigDecimal("100"), 5L, ExchangeSimulado.BIT2ME));

        verify(instanciaRepo, never()).save(any());
        verify(runtimeCoordinator, never()).ejecutarTradeEnTiempoReal(any(), any());
    }

    @Test
    @DisplayName("✓ Si el exchange no cuadra, el motor no se lanza y la estrategia queda DETENIDA")
    void does_not_start_when_the_exchange_does_not_match() {
        InstanciaEstrategia inst = crearInstanciaTest(7L, EstadoEstrategia.DETENIDA);
        when(instanciaRepo.findByIdWithLock(7L)).thenReturn(Optional.of(inst));
        doThrow(new com.bottrading.shared.exceptions.ValidationException("no cuadra")).when(modoReal)
                .prepararArranque(7L);

        org.junit.jupiter.api.Assertions.assertThrows(com.bottrading.shared.exceptions.ValidationException.class,
                () -> lifecycleService.iniciarEstrategiaDetenida(7L));

        assertThat(inst.getEstado(), is(EstadoEstrategia.DETENIDA));
        verify(runtimeCoordinator, never()).ejecutarTradeEnTiempoReal(any(), any());
    }

    @Nested
    @DisplayName("Reanudar al arrancar (24/7)")
    class ReanudarAlArrancarTests {

        @Test
        @DisplayName("✓ Una estrategia nueva y una reanudada quedan marcadas para reanudar")
        void started_strategies_are_marked() {
            doReturn(crearInstanciaTest(42L, EstadoEstrategia.CREADA))
                    .when(accountingService).activateStrategy(anyLong(), anyLong(), any());
            InstanciaEstrategia nueva = lifecycleService.crearYActivarEstrategia("S", "m", "1h", List.of("BTCUSDT"),
                    false, 1L, new BigDecimal("0.01"), new BigDecimal("100"), 5L, ExchangeSimulado.BIT2ME);
            InstanciaEstrategia pausada = crearInstanciaTest(10L, EstadoEstrategia.DETENIDA);
            doReturn(Optional.of(pausada)).when(instanciaRepo).findByIdWithLock(10L);

            lifecycleService.iniciarEstrategiaDetenida(10L);

            assertThat(nueva.isReanudarAlArrancar(), is(true));
            assertThat(pausada.isReanudarAlArrancar(), is(true));
        }

        @Test
        @DisplayName("✓ Parar a mano quita la marca; el apagado de la aplicación la conserva")
        void manual_stop_clears_the_mark_but_shutdown_keeps_it() {
            InstanciaEstrategia aMano = crearInstanciaTest(1L, EstadoEstrategia.ACTIVA);
            InstanciaEstrategia porApagado = crearInstanciaTest(2L, EstadoEstrategia.ACTIVA);
            aMano.setReanudarAlArrancar(true);
            porApagado.setReanudarAlArrancar(true);
            doReturn(Optional.of(aMano)).when(instanciaRepo).findByIdWithLock(1L);
            doReturn(Optional.of(porApagado)).when(instanciaRepo).findByIdWithLock(2L);
            doReturn(Set.of(2L)).when(runtimeCoordinator).getIdsEstrategiasActivas();

            lifecycleService.detenerEstrategia(1L);
            lifecycleService.pausarPorApagado();

            assertThat(aMano.getEstado(), is(EstadoEstrategia.DETENIDA));
            assertThat(aMano.isReanudarAlArrancar(), is(false));
            assertThat(porApagado.getEstado(), is(EstadoEstrategia.DETENIDA));
            assertThat(porApagado.isReanudarAlArrancar(), is(true));
        }

        @Test
        @DisplayName("✓ Parar a mano una estrategia ya DETENIDA también quita la marca")
        void stopping_an_already_paused_strategy_clears_the_mark() {
            InstanciaEstrategia pausada = crearInstanciaTest(3L, EstadoEstrategia.DETENIDA);
            pausada.setReanudarAlArrancar(true);
            doReturn(Optional.of(pausada)).when(instanciaRepo).findByIdWithLock(3L);

            lifecycleService.detenerEstrategia(3L);

            assertThat(pausada.isReanudarAlArrancar(), is(false));
        }

        @Test
        @DisplayName("✓ Al arrancar se reanudan las marcadas y una que falla no impide las demás")
        void resumes_marked_strategies_even_if_one_fails() {
            InstanciaEstrategia rota = crearInstanciaTest(1L, EstadoEstrategia.DETENIDA);
            InstanciaEstrategia buena = crearInstanciaTest(2L, EstadoEstrategia.DETENIDA);
            doReturn(List.of(rota, buena)).when(instanciaRepo)
                    .findByEstadoAndReanudarAlArrancarTrue(EstadoEstrategia.DETENIDA);
            doReturn(Optional.of(rota)).when(instanciaRepo).findByIdWithLock(1L);
            doReturn(Optional.of(buena)).when(instanciaRepo).findByIdWithLock(2L);
            doThrow(new IllegalStateException("sin python")).doNothing().when(runtimeCoordinator)
                    .ejecutarTradeEnTiempoReal(any(), any());

            lifecycleService.reanudarMarcadas();

            verify(runtimeCoordinator, times(2)).ejecutarTradeEnTiempoReal(any(), any());
            assertThat(buena.getEstado(), is(EstadoEstrategia.ACTIVA));
            assertThat(rota.getEstado(), is(EstadoEstrategia.DETENIDA)); // lanzarRuntime la devuelve a DETENIDA
        }

        @Test
        @DisplayName("✓ El gancho de arranque reanuda solo con autoresume activo, y después de reconciliar")
        void startup_hook_resumes_only_when_enabled() {
            com.bottrading.strategy.application.port.in.StrategyLifecycleUseCase useCase =
                    org.mockito.Mockito.mock(com.bottrading.strategy.application.port.in.StrategyLifecycleUseCase.class);

            new StrategyLifecycleHooks(useCase, false).alArrancar();
            verify(useCase, never()).reanudarMarcadas();

            new StrategyLifecycleHooks(useCase, true).alArrancar();
            org.mockito.InOrder orden = org.mockito.Mockito.inOrder(useCase);
            orden.verify(useCase, times(2)).reconciliarEstadoConRuntime();
            orden.verify(useCase).reanudarMarcadas();
        }
    }

    @Test
    @DisplayName("Con una serie inventada no se crea la estrategia ni se reservan fondos (#192)")
    void serie_inventada_no_reserva_fondos() {
        doThrow(new com.bottrading.shared.exceptions.ValidationException("serie desconocida"))
                .when(datosExternos).comprobar("Rara", List.of("BTCUSDT"));

        org.junit.jupiter.api.Assertions.assertThrows(
                com.bottrading.shared.exceptions.ValidationException.class,
                () -> lifecycleService.iniciarTradeRT("Rara.py", null, "1h", List.of("BTCUSDT"), false, 1L,
                        new BigDecimal("0.01"), new BigDecimal("100"), 1L, ExchangeSimulado.BIT2ME));

        verify(instanciaRepo, never()).save(any());
        org.mockito.Mockito.verifyNoInteractions(accountingService, runtimeCoordinator);
    }
}
