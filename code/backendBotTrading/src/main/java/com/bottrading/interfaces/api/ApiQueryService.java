package com.bottrading.interfaces.api;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.bottrading.interfaces.api.ApiViews.LedgerLine;
import com.bottrading.interfaces.api.ApiViews.Pnl;
import com.bottrading.interfaces.api.ApiViews.PnlPoint;
import com.bottrading.interfaces.api.ApiViews.Position;
import com.bottrading.interfaces.api.ApiViews.Status;
import com.bottrading.interfaces.api.ApiViews.Strategy;
import com.bottrading.interfaces.api.ApiViews.Wallet;
import com.bottrading.strategy.application.StrategyLifecycleHooks;
import com.bottrading.strategy.application.port.in.StrategyLifecycleUseCase;
import com.bottrading.strategy.domain.EstadoEstrategia;
import com.bottrading.strategy.domain.InstanciaEstrategia;
import com.bottrading.strategy.domain.InstanciaEstrategiaRepository;
import com.bottrading.trading.domain.LedgerEntry;
import com.bottrading.trading.domain.LedgerRepository;
import com.bottrading.trading.domain.Posicion;
import com.bottrading.trading.domain.PosicionRepository;
import com.bottrading.wallet.infrastructure.persistence.WalletRepository;

import lombok.extern.slf4j.Slf4j;

/** Consultas de solo lectura para la API: todo es lectura y se devuelve ya aplanado en {@link ApiViews}. */
@Slf4j
@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Transactional(readOnly = true)
public class ApiQueryService {

    static final int MAX_LIMIT = 500;
    /** La copia es diaria: pasados dos días se ha saltado al menos una. */
    private static final Duration COPIA_ATRASADA = Duration.ofHours(48);

    private final InstanciaEstrategiaRepository instanciaRepo;
    private final PosicionRepository posicionRepo;
    private final LedgerRepository ledgerRepo;
    private final WalletRepository walletRepo;
    private final StrategyLifecycleUseCase lifecycle;
    private final StrategyLifecycleHooks hooks;
    private final String carpetaCopias;
    private final Path marcaCopia;

    public ApiQueryService(InstanciaEstrategiaRepository instanciaRepo, PosicionRepository posicionRepo,
            LedgerRepository ledgerRepo, WalletRepository walletRepo, StrategyLifecycleUseCase lifecycle,
            StrategyLifecycleHooks hooks, @Value("${cryptoapp.backup.dir}") String carpetaCopias,
            @Value("${cryptoapp.backup.marca}") Path marcaCopia) {
        this.instanciaRepo = instanciaRepo;
        this.posicionRepo = posicionRepo;
        this.ledgerRepo = ledgerRepo;
        this.walletRepo = walletRepo;
        this.lifecycle = lifecycle;
        this.hooks = hooks;
        this.carpetaCopias = carpetaCopias;
        this.marcaCopia = marcaCopia;
    }

    /**
     * DOWN si alguna estrategia ACTIVA se quedó sin proceso o alguna de sus monedas sin datos, o si alguna que debía
     * reanudarse sola no ha arrancado; si no, UP.
     */
    public Status status() {
        Set<Long> vivas = lifecycle.idsConProceso();
        List<Long> activas = instanciaRepo.findByEstado(EstadoEstrategia.ACTIVA).stream()
                .map(InstanciaEstrategia::getId).toList();
        List<Long> sinProceso = activas.stream().filter(id -> !vivas.contains(id)).toList();
        Map<Long, List<String>> sinDatos = new HashMap<>(lifecycle.simbolosSinDatos());
        sinDatos.keySet().retainAll(activas);
        Map<Long, List<String>> sinExternos = new HashMap<>(lifecycle.sinExternos());
        sinExternos.keySet().retainAll(activas);
        List<Long> sinArrancar = sinArrancar();
        boolean sana = sinProceso.isEmpty() && sinDatos.isEmpty() && sinArrancar.isEmpty();
        Instant ultimaCopia = ultimaCopia();
        // Sin carpeta configurada no hay copias que esperar.
        boolean copiaAtrasada = !carpetaCopias.isBlank()
                && (ultimaCopia == null || ultimaCopia.isBefore(Instant.now().minus(COPIA_ATRASADA)));
        return new Status(sana ? "UP" : "DOWN", activas, sinProceso, sinDatos, sinExternos, sinArrancar,
                ultimaCopia, copiaAtrasada);
    }

    /** Fecha del fichero que deja deploy/copia-bd.sh al terminar bien; null si no hay. */
    private Instant ultimaCopia() {
        try {
            return Files.getLastModifiedTime(marcaCopia).toInstant();
        } catch (NoSuchFileException e) {
            return null;
        } catch (IOException e) {
            log.warn("No se puede leer la marca de la copia {}", marcaCopia, e);
            return null;
        }
    }

    /** Una parada a mano quita la marca: DETENIDA y marcada es que no ha podido arrancar. */
    private List<Long> sinArrancar() {
        if (!hooks.reanudacionAutomatica()) {
            return List.of();
        }
        return instanciaRepo.findByEstadoAndReanudarAlArrancarTrue(EstadoEstrategia.DETENIDA).stream()
                .map(InstanciaEstrategia::getId).toList();
    }

    public List<Strategy> strategies() {
        return instanciaRepo.findAll(Sort.by(Sort.Direction.DESC, "id")).stream().map(this::toView).toList();
    }

    public Optional<Strategy> strategy(Long strategyId) {
        return instanciaRepo.findById(strategyId).map(this::toView);
    }

    public boolean exists(Long strategyId) {
        return instanciaRepo.existsById(strategyId);
    }

    public List<Position> positions(Long strategyId, boolean abiertas, int limit) {
        return posicionRepo.findByInstanciaIdAndAbiertaOrderByIdDesc(strategyId, abiertas, page(limit)).stream()
                .map(ApiQueryService::toView).toList();
    }

    public List<LedgerLine> ledger(Long strategyId, int limit) {
        return ledgerRepo.findByEstrategiaIdOrderByIdDesc(strategyId, page(limit)).stream()
                .map(ApiQueryService::toView).toList();
    }

    public List<Wallet> wallets() {
        return walletRepo.findAll(Sort.by("id")).stream().map(ApiQueryService::toView).toList();
    }

    /** Resultados netos de las operaciones cerradas, con la serie acumulada para dibujar la curva. */
    public Pnl pnl(Long strategyId) {
        List<Posicion> cerradas = posicionRepo.findByInstanciaIdAndAbiertaFalseOrderByFechaCierreAsc(strategyId);
        BigDecimal acumulado = BigDecimal.ZERO;
        BigDecimal comisiones = BigDecimal.ZERO;
        long ganadas = 0;
        long perdidas = 0;
        List<PnlPoint> serie = new ArrayList<>(cerradas.size());
        for (Posicion p : cerradas) {
            BigDecimal pnl = Optional.ofNullable(p.getPnl()).orElse(BigDecimal.ZERO);
            acumulado = acumulado.add(pnl);
            comisiones = comisiones.add(Optional.ofNullable(p.getComisiones()).orElse(BigDecimal.ZERO));
            if (pnl.signum() > 0) {
                ganadas++;
            } else if (pnl.signum() < 0) {
                perdidas++;
            }
            serie.add(new PnlPoint(p.getFechaCierre(), pnl, acumulado));
        }
        return new Pnl(cerradas.size(), ganadas, perdidas, acumulado, comisiones, serie);
    }

    /** Límite pedido, acotado a 1..{@value #MAX_LIMIT}. */
    static PageRequest page(int limit) {
        return PageRequest.of(0, Math.max(1, Math.min(limit, MAX_LIMIT)));
    }

    private Strategy toView(InstanciaEstrategia i) {
        return new Strategy(i.getId(), i.getNombreEstrategia(), i.getNombreModelo(), i.getEstado().name(),
                i.getTimeframe(), i.getSimbolos(), i.getCapitalAsignado(), i.getCapitalReservado(),
                i.getCapitalComprometido(), i.getRiesgoAbierto(), i.getRiskPerTrade(), i.isEsReal(),
                i.getUsuarioId(), i.getWalletAsociada(), posicionRepo.countByInstanciaIdAndAbiertaTrue(i.getId()),
                i.getExchangeSimulado().nombre());
    }

    private static Position toView(Posicion p) {
        return new Position(p.getId(), p.getSimbolo(), p.getLado().name(), p.isAbierta(), p.getPrecioEntrada(),
                p.getUnidades(), p.getMargenInvertido(), p.getStopLoss(), p.getTakeProfit(), p.getRiesgo(),
                p.getPrecioSalida(), p.getPnl(), p.getComisiones(), p.getFechaCreacion(), p.getFechaCierre());
    }

    private static LedgerLine toView(LedgerEntry e) {
        return new LedgerLine(e.getId(), e.getWalletId(), e.getEstrategiaId(), e.getType().name(), e.getAmount(),
                e.getBalanceAfter(), e.getReference(), e.getTimestamp());
    }

    private static Wallet toView(com.bottrading.wallet.domain.Wallet w) {
        return new Wallet(w.getId(), w.getNombre(), w.getUsuarioId(), w.getType().name(), w.isActive(),
                w.getBalanceReal(), w.getBalanceDisponible());
    }
}
