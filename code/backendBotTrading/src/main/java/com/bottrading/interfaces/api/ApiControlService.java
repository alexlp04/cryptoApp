package com.bottrading.interfaces.api;

import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;

import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.stereotype.Service;

import com.bottrading.interfaces.api.ApiControlController.NewStrategy;
import com.bottrading.interfaces.api.ApiControlController.NewWallet;
import com.bottrading.interfaces.api.ApiViews.Strategy;
import com.bottrading.market.domain.Timeframe;
import com.bottrading.shared.exceptions.ValidationException;
import com.bottrading.shared.utils.CommandParser;
import com.bottrading.shared.utils.PathConfig;
import com.bottrading.strategy.application.port.in.StrategyLifecycleUseCase;
import com.bottrading.strategy.domain.EstadoEstrategia;
import com.bottrading.user.application.port.in.GetUsuarioUseCase;
import com.bottrading.wallet.application.port.in.WalletManagementUseCase;
import com.bottrading.wallet.domain.Wallet;
import com.bottrading.wallet.infrastructure.persistence.WalletRepository;

import lombok.RequiredArgsConstructor;

/**
 * Operaciones de la API con las mismas comprobaciones que la CLI (comando {@code trade}). Los fondos, el tipo de wallet
 * y el capital positivo los valida el dominio al activar. Una estrategia pertenece al dueño de la wallet que la financia.
 */
@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@RequiredArgsConstructor
public class ApiControlService {

    private static final BigDecimal MAX_RISK = new BigDecimal("0.10");

    private final StrategyLifecycleUseCase lifecycle;
    private final WalletManagementUseCase wallets;
    private final GetUsuarioUseCase usuarios;
    private final WalletRepository walletRepo;
    private final ApiQueryService queries;

    public Long crearWallet(NewWallet w) {
        exigir(w.nombre() != null && !w.nombre().isBlank(), "nombre es obligatorio");
        exigir(w.saldo() != null && w.saldo().signum() > 0, "saldo debe ser mayor que cero");
        exigir(w.usuario() != null, "usuario es obligatorio");
        return wallets.crearWalletDePapel(usuarios.obtenerPorNombre(w.usuario()).getId(), w.nombre().trim(), w.saldo());
    }

    public Strategy lanzar(NewStrategy s) {
        exigir(s.estrategia() != null && PathConfig.existeEstrategia(s.estrategia()),
                "no existe la estrategia " + s.estrategia());
        exigir(s.timeframe() != null && Timeframe.buscar(s.timeframe()).isPresent(),
                "timeframe no soportado: " + s.timeframe());
        exigir(s.riesgo() != null && s.riesgo().signum() > 0 && s.riesgo().compareTo(MAX_RISK) <= 0,
                "riesgo debe estar entre 0 (exclusivo) y 0.10");
        exigir(s.simbolos() != null && !s.simbolos().isEmpty(), "simbolos es obligatorio");
        List<String> simbolos = s.simbolos().stream()
                .map(x -> x == null ? "" : x.toUpperCase(Locale.ROOT)).distinct().toList();
        for (String simbolo : simbolos) {
            exigir(CommandParser.esSimboloValido(simbolo), "símbolo inválido: " + simbolo);
            exigir(s.modelo() == null || PathConfig.existeModelo(s.modelo(), s.timeframe(), simbolo),
                    "no existe el modelo " + s.modelo() + " para " + simbolo + " en " + s.timeframe());
        }
        exigir(s.walletId() != null, "walletId es obligatorio");
        Wallet wallet = walletRepo.findById(s.walletId())
                .orElseThrow(() -> new ValidationException("no existe la wallet " + s.walletId()));

        Long id = lifecycle.iniciarTradeRT(s.estrategia(), s.modelo(), s.timeframe(), simbolos, false, wallet.getId(),
                s.riesgo(), s.capital(), wallet.getUsuarioId());
        return ver(id);
    }

    public Strategy parar(Long id) {
        ver(id);
        lifecycle.detenerEstrategia(id);
        return enEstado(id, EstadoEstrategia.DETENIDA);
    }

    public Strategy reanudar(Long id) {
        ver(id);
        lifecycle.iniciarEstrategiaDetenida(id);
        return enEstado(id, EstadoEstrategia.ACTIVA);
    }

    /** El ciclo de vida ignora en silencio una transición imposible (p. ej. reanudar una TERMINADA): aquí se dice. */
    private Strategy enEstado(Long id, EstadoEstrategia esperado) {
        Strategy s = ver(id);
        exigir(esperado.name().equals(s.estado()), "la estrategia " + id + " está " + s.estado());
        return s;
    }

    private Strategy ver(Long id) {
        return queries.strategy(id).orElseThrow(() -> new ValidationException("no existe la estrategia " + id));
    }

    private static void exigir(boolean ok, String error) {
        if (!ok) {
            throw new ValidationException(error);
        }
    }
}
