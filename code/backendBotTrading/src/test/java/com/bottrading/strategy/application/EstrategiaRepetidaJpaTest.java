package com.bottrading.strategy.application;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.jdbc.JdbcTestUtils;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.bottrading.shared.domain.ExchangeSimulado;
import com.bottrading.shared.exceptions.ValidationException;
import com.bottrading.strategy.domain.EstadoEstrategia;
import com.bottrading.strategy.domain.InstanciaEstrategia;
import com.bottrading.strategy.domain.InstanciaEstrategiaRepository;
import com.bottrading.strategy.infrastructure.persistence.InstanciaEstrategiaPersistenceAdapter;
import com.bottrading.trading.application.AccountingService;
import com.bottrading.trading.application.port.in.ProcessSignalUseCase;
import com.bottrading.trading.application.port.in.RealModeUseCase;
import com.bottrading.trading.infrastructure.bridge.StrategyRuntimeCoordinator;
import com.bottrading.trading.infrastructure.persistence.LedgerPersistenceAdapter;
import com.bottrading.trading.infrastructure.persistence.PosicionPersistenceAdapter;
import com.bottrading.wallet.domain.Wallet;
import com.bottrading.wallet.domain.WalletType;
import com.bottrading.wallet.infrastructure.persistence.WalletPersistenceAdapter;
import com.bottrading.wallet.infrastructure.persistence.WalletRepository;

/** Sin transacción de test: cada alta confirma o deshace la suya, como en la aplicación. */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("schema")
@Import({StrategyLifecycleApplicationService.class, AccountingService.class, InstanciaEstrategiaPersistenceAdapter.class,
        PosicionPersistenceAdapter.class, WalletPersistenceAdapter.class, LedgerPersistenceAdapter.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@DisplayName("No se lanza dos veces la misma estrategia")
class EstrategiaRepetidaJpaTest {

    @Autowired
    private StrategyLifecycleApplicationService lifecycle;
    @Autowired
    private InstanciaEstrategiaRepository instancias;
    @Autowired
    private WalletRepository wallets;
    @Autowired
    private JdbcTemplate jdbc;
    @MockBean
    private ProcessSignalUseCase senales;
    @MockBean
    private StrategyRuntimeCoordinator runtime;
    @MockBean
    private RealModeUseCase modoReal;
    @MockBean
    private com.bottrading.strategy.application.port.out.ComprobarDatosExternosPort datosExternos;

    private Long walletId;

    @BeforeEach
    void crear() {
        jdbc.update("INSERT INTO usuario (id, nombre, password_hash, eliminado) VALUES (99, 'u', 'x', 0)");
        walletId = wallet("uno");
    }

    @AfterEach
    void limpiar() {
        JdbcTestUtils.deleteFromTables(jdbc, "ledger_entry", "instancia_simbolos", "instancia_estrategia", "wallet",
                "usuario");
    }

    private Long wallet(String nombre) {
        Wallet w = new Wallet();
        w.setNombre(nombre);
        w.setUsuarioId(99L);
        w.setBalanceReal(new BigDecimal("1000"));
        w.setBalanceDisponible(new BigDecimal("1000"));
        w.setType(WalletType.PAPER);
        return wallets.save(w).getId();
    }

    private Long lanzar(String estrategia, String modelo, String tf, Long wallet, String... monedas) {
        return lifecycle.iniciarTradeRT(estrategia, modelo, tf, List.of(monedas), false, wallet,
                new BigDecimal("0.02"), new BigDecimal("100"), 99L, ExchangeSimulado.BIT2ME);
    }

    @ParameterizedTest
    @CsvSource(value = {"null, ACTIVA, 1h", "m, ACTIVA, 1h", "null, DETENIDA, 1h", "null, ACTIVA, 1H"},
            nullValues = "null")
    @DisplayName("La repetida se rechaza con el id y el estado, sin fila nueva ni capital reservado")
    void duplicate_is_rejected_and_nothing_is_saved(String modelo, EstadoEstrategia estado, String tf) {
        Long primera = lanzar("S", modelo, "1h", walletId, "BTCUSDT", "ETHUSDT");
        if (estado == EstadoEstrategia.DETENIDA) {
            lifecycle.detenerEstrategia(primera);
        }

        ValidationException error = assertThrows(ValidationException.class,
                () -> lanzar("S", modelo, tf, walletId, "ETHUSDT", "SOLUSDT"));

        assertEquals("Ya hay una estrategia igual sin terminar: la " + primera + " (" + estado
                + "). Termínala o usa otra wallet", error.getMessage());
        assertEquals(1, instancias.count());
        assertEquals(1, JdbcTestUtils.countRowsInTable(jdbc, "ledger_entry"));
        assertEquals(0, new BigDecimal("900").compareTo(
                wallets.findById(walletId).orElseThrow().getBalanceDisponible()));
    }

    @ParameterizedTest
    @CsvSource(value = {
        "Otra, null, 1h, false, BTCUSDT",
        "S, m, 1h, false, BTCUSDT",
        "S, null, 4h, false, BTCUSDT",
        "S, null, 1h, true, BTCUSDT",
        "S, null, 1h, false, SOLUSDT",
    }, nullValues = "null")
    @DisplayName("Si cambia la estrategia, el modelo, la temporalidad o la wallet, o no comparten moneda, se lanza")
    void different_strategy_is_launched(String estrategia, String modelo, String tf, boolean otraWallet,
            String moneda) {
        lanzar("S", null, "1h", walletId, "BTCUSDT");
        Long destino = otraWallet ? wallet("dos") : walletId;

        assertDoesNotThrow(() -> lanzar(estrategia, modelo, tf, destino, moneda));
        assertEquals(2, instancias.count());
    }

    @ParameterizedTest
    @CsvSource({"S, S.py", "S.py, S"})
    @DisplayName("El nombre con .py y sin él es la misma estrategia")
    void py_extension_does_not_make_it_different(String primera, String segunda) {
        lanzar(primera, null, "1h", walletId, "BTCUSDT");

        assertThrows(ValidationException.class, () -> lanzar(segunda, null, "1h", walletId, "BTCUSDT"));
        assertEquals("S", instancias.findAll().getFirst().getNombreEstrategia());
    }

    @Test
    @DisplayName("Una terminada no impide lanzar otra igual")
    void terminated_one_does_not_count() {
        InstanciaEstrategia primera = instancias.findById(lanzar("S", null, "1h", walletId, "BTCUSDT")).orElseThrow();
        primera.setEstado(EstadoEstrategia.TERMINADA);
        instancias.save(primera);

        assertDoesNotThrow(() -> lanzar("S", null, "1h", walletId, "BTCUSDT"));
    }

    @Test
    @DisplayName("Dos altas iguales a la vez: solo se crea una")
    void only_one_of_two_concurrent_launches_succeeds() {
        CyclicBarrier salida = new CyclicBarrier(2);
        List<CompletableFuture<Boolean>> altas = List.of(altaALaVez(salida), altaALaVez(salida));

        long creadas = altas.stream().filter(CompletableFuture::join).count();

        assertEquals(1, creadas);
        assertEquals(1, instancias.count());
    }

    /** true si la crea, false si se rechaza por repetida; cualquier otro fallo hace fallar el test. */
    private CompletableFuture<Boolean> altaALaVez(CyclicBarrier salida) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                salida.await();
                lanzar("S", null, "1h", walletId, "BTCUSDT");
                return true;
            } catch (ValidationException e) {
                return false;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }
}
