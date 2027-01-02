package com.bottrading.interfaces.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.bottrading.interfaces.api.ApiViews.Pnl;
import com.bottrading.interfaces.api.ApiViews.Status;
import com.bottrading.strategy.application.StrategyLifecycleHooks;
import com.bottrading.strategy.application.port.in.StrategyLifecycleUseCase;
import com.bottrading.strategy.domain.EstadoEstrategia;
import com.bottrading.strategy.domain.InstanciaEstrategia;
import com.bottrading.strategy.domain.InstanciaEstrategiaRepository;
import com.bottrading.trading.domain.LedgerRepository;
import com.bottrading.trading.domain.Posicion;
import com.bottrading.trading.domain.PosicionRepository;
import com.bottrading.wallet.infrastructure.persistence.WalletRepository;

@DisplayName("API de solo lectura: consultas")
class ApiQueryServiceTest {

    private InstanciaEstrategiaRepository instanciaRepo;
    private PosicionRepository posicionRepo;
    private StrategyLifecycleUseCase lifecycle;
    private ApiQueryService service;
    @TempDir
    private Path logs;

    @BeforeEach
    void setUp() {
        instanciaRepo = mock(InstanciaEstrategiaRepository.class);
        posicionRepo = mock(PosicionRepository.class);
        lifecycle = mock(StrategyLifecycleUseCase.class);
        service = servicio(true, "");
    }

    private ApiQueryService servicio(boolean reanudacion, String carpetaCopias) {
        return new ApiQueryService(instanciaRepo, posicionRepo, mock(LedgerRepository.class),
                mock(WalletRepository.class), lifecycle, new StrategyLifecycleHooks(lifecycle, reanudacion),
                carpetaCopias, logs.resolve("ultima-copia"));
    }

    private Instant copiaHace(Duration antiguedad) throws IOException {
        Instant momento = Instant.now().minus(antiguedad).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        Path marca = Files.writeString(logs.resolve("ultima-copia"), "");
        Files.setLastModifiedTime(marca, FileTime.from(momento));
        return momento;
    }

    private InstanciaEstrategia activa(long id) {
        InstanciaEstrategia i = new InstanciaEstrategia();
        i.setId(id);
        i.setEstado(EstadoEstrategia.ACTIVA);
        return i;
    }

    private Posicion cerrada(String pnl, String comisiones, long segundo) {
        Posicion p = new Posicion();
        p.setPnl(new BigDecimal(pnl));
        p.setComisiones(new BigDecimal(comisiones));
        p.setFechaCierre(Instant.ofEpochSecond(segundo));
        return p;
    }

    @Test
    @DisplayName("El estado es DOWN si una estrategia ACTIVA no tiene proceso vivo")
    void status_is_down_when_an_active_strategy_has_no_process() {
        when(instanciaRepo.findByEstado(EstadoEstrategia.ACTIVA)).thenReturn(List.of(activa(1), activa(2)));
        when(lifecycle.idsConProceso()).thenReturn(Set.of(1L));

        Status status = service.status();

        assertEquals("DOWN", status.status());
        assertEquals(List.of(2L), status.sinProceso());
    }

    @Test
    @DisplayName("Con proceso vivo pero una moneda sin datos, el estado es DOWN y la nombra (#181)")
    void status_is_down_when_a_symbol_has_no_data() {
        when(instanciaRepo.findByEstado(EstadoEstrategia.ACTIVA)).thenReturn(List.of(activa(1)));
        when(lifecycle.idsConProceso()).thenReturn(Set.of(1L));
        when(lifecycle.simbolosSinDatos()).thenReturn(Map.of(1L, List.of("BTCUSDT"), 9L, List.of("ETHUSDT")));

        Status status = service.status();

        assertEquals("DOWN", status.status());
        assertEquals(List.of(), status.sinProceso());
        assertEquals(Map.of(1L, List.of("BTCUSDT")), status.sinDatos());
    }

    @Test
    @DisplayName("Sin estrategias activas o con todas vivas, el estado es UP")
    void status_is_up_when_all_active_strategies_are_alive() {
        when(instanciaRepo.findByEstado(EstadoEstrategia.ACTIVA)).thenReturn(List.of(activa(1)));
        when(lifecycle.idsConProceso()).thenReturn(Set.of(1L));
        assertEquals("UP", service.status().status());

        when(instanciaRepo.findByEstado(EstadoEstrategia.ACTIVA)).thenReturn(List.of());
        assertEquals("UP", service.status().status());
    }

    @Test
    @DisplayName("Una DETENIDA marcada para reanudar no ha arrancado: DOWN y la nombra (#181)")
    void status_is_down_when_a_marked_strategy_did_not_start() {
        InstanciaEstrategia parada = activa(3);
        parada.setEstado(EstadoEstrategia.DETENIDA);
        when(instanciaRepo.findByEstadoAndReanudarAlArrancarTrue(EstadoEstrategia.DETENIDA))
                .thenReturn(List.of(parada));

        Status status = service.status();

        assertEquals("DOWN", status.status());
        assertEquals(List.of(3L), status.sinArrancar());
    }

    @Test
    @DisplayName("Sin reanudación automática, una DETENIDA marcada es normal: UP (#181)")
    void status_is_up_with_a_marked_strategy_when_autoresume_is_off() {
        when(instanciaRepo.findByEstadoAndReanudarAlArrancarTrue(EstadoEstrategia.DETENIDA))
                .thenReturn(List.of(activa(3)));
        Status status = servicio(false, "").status();

        assertEquals("UP", status.status());
        assertEquals(List.of(), status.sinArrancar());
    }

    @Test
    @DisplayName("Sin carpeta de copias configurada no hay copia atrasada")
    void backup_is_not_late_when_no_folder_is_configured() {
        Status status = service.status();

        assertNull(status.ultimaCopia());
        assertFalse(status.copiaAtrasada());
    }

    @Test
    @DisplayName("Una copia reciente no está atrasada")
    void backup_is_not_late_when_recent() throws IOException {
        Instant momento = copiaHace(Duration.ofHours(47));

        Status status = servicio(true, "/mnt/data/copias").status();

        assertEquals(momento, status.ultimaCopia());
        assertFalse(status.copiaAtrasada());
    }

    @Test
    @DisplayName("Una copia de hace 49 horas está atrasada, sin que cambie el estado")
    void backup_is_late_after_48_hours() throws IOException {
        copiaHace(Duration.ofHours(49));

        Status status = servicio(true, "/mnt/data/copias").status();

        assertTrue(status.copiaAtrasada());
        assertEquals("UP", status.status());
    }

    @Test
    @DisplayName("Con carpeta configurada y sin ninguna copia, está atrasada")
    void backup_is_late_when_there_is_none() {
        Status status = servicio(true, "/mnt/data/copias").status();

        assertNull(status.ultimaCopia());
        assertTrue(status.copiaAtrasada());
        assertEquals("UP", status.status());
    }

    @Test
    @DisplayName("El PnL acumula neto, cuenta ganadas y perdidas y suma comisiones; las operaciones sin PnL cuentan 0")
    void pnl_accumulates_closed_trades() {
        when(posicionRepo.findByInstanciaIdAndAbiertaFalseOrderByFechaCierreAsc(1L)).thenReturn(List.of(
                cerrada("10.5", "0.5", 1), cerrada("-4", "0.4", 2), cerrada("0", "0.1", 3)));

        Pnl pnl = service.pnl(1L);

        assertEquals(3, pnl.operaciones());
        assertEquals(1, pnl.ganadas());
        assertEquals(1, pnl.perdidas());
        assertEquals(0, pnl.pnlTotal().compareTo(new BigDecimal("6.5")));
        assertEquals(0, pnl.comisiones().compareTo(new BigDecimal("1.0")));
        assertEquals(0, pnl.serie().get(1).acumulado().compareTo(new BigDecimal("6.5")));
    }

    @Test
    @DisplayName("El límite de resultados se acota a 1..500")
    void clamps_the_page_size() {
        assertEquals(1, ApiQueryService.page(0).getPageSize());
        assertEquals(1, ApiQueryService.page(-5).getPageSize());
        assertEquals(500, ApiQueryService.page(100_000).getPageSize());
        assertEquals(100, ApiQueryService.page(100).getPageSize());
        when(posicionRepo.findByInstanciaIdAndAbiertaOrderByIdDesc(eq(1L), eq(true), any())).thenReturn(List.of());
        assertTrue(service.positions(1L, true, 10).isEmpty());
    }

    @Test
    @DisplayName("Sin datos externos no puede comprar pero sigue UP, y solo cuentan las activas (#192)")
    void sin_externos_no_cambia_el_estado() {
        when(instanciaRepo.findByEstado(EstadoEstrategia.ACTIVA)).thenReturn(List.of(activa(1)));
        when(lifecycle.idsConProceso()).thenReturn(Set.of(1L));
        when(lifecycle.sinExternos()).thenReturn(Map.of(1L, List.of("funding"), 9L, List.of("vix")));

        Status status = service.status();

        assertEquals("UP", status.status());
        assertEquals(Map.of(1L, List.of("funding")), status.sinExternos());
    }
}
