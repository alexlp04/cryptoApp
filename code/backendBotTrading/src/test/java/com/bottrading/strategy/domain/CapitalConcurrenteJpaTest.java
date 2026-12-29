package com.bottrading.strategy.domain;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.orm.jpa.EntityManagerHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;

/**
 * Una petición lee una estrategia, otro hilo cambia su capital y la petición la modifica con bloqueo.
 * Sin transacción de test: cada paso confirma la suya, como en la aplicación.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("schema")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class CapitalConcurrenteJpaTest {

    @Autowired
    private InstanciaEstrategiaRepository repo;

    @Autowired
    private PlatformTransactionManager txManager;

    @Autowired
    private EntityManagerFactory emf;

    private TransactionTemplate tx;
    private Long id;

    @BeforeEach
    void crearEstrategia() {
        tx = new TransactionTemplate(txManager);
        id = repo.save(InstanciaEstrategia.inicializar("S", null, "1h", List.of("BTCUSDT"), false, 905L,
                new BigDecimal("0.02"), new BigDecimal("100"))).getId();
    }

    @AfterEach
    void borrarEstrategia() {
        repo.deleteById(id);
    }

    @Test
    @DisplayName("Con una sesión por transacción, el bloqueo lee el capital nuevo y no lo pisa (#181)")
    void locked_read_sees_capital_changed_by_another_thread() {
        leerCambiarEnOtroHiloYDetener();

        assertCapital("50");
    }

    @Test
    @DisplayName("Con la sesión compartida de open-in-view, el bloqueo devuelve el capital viejo y lo guarda (#181)")
    void shared_session_overwrites_capital_with_stale_value() {
        EntityManager em = emf.createEntityManager();
        TransactionSynchronizationManager.bindResource(emf, new EntityManagerHolder(em));
        try {
            leerCambiarEnOtroHiloYDetener();
        } finally {
            TransactionSynchronizationManager.unbindResource(emf);
            em.close();
        }

        assertCapital("100");
    }

    private void leerCambiarEnOtroHiloYDetener() {
        repo.findById(id).orElseThrow();

        // El otro hilo no hereda la sesión de este: los recursos de Spring van por hilo.
        CompletableFuture.runAsync(() -> tx.executeWithoutResult(status ->
                repo.findByIdWithLock(id).orElseThrow().setCapitalReservado(new BigDecimal("50")))).join();

        tx.executeWithoutResult(status ->
                repo.findByIdWithLock(id).orElseThrow().setEstado(EstadoEstrategia.DETENIDA));
    }

    private void assertCapital(String esperado) {
        InstanciaEstrategia guardada = repo.findById(id).orElseThrow();
        assertEquals(EstadoEstrategia.DETENIDA, guardada.getEstado());
        assertEquals(0, new BigDecimal(esperado).compareTo(guardada.getCapitalReservado()),
                "capital reservado: " + guardada.getCapitalReservado());
    }
}
