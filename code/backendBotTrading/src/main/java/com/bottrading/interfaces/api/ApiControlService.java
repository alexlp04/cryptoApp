package com.bottrading.interfaces.api;

import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;

import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.stereotype.Service;

import com.bottrading.interfaces.api.ApiControlController.NewStrategy;
import com.bottrading.interfaces.api.ApiControlController.NewUser;
import com.bottrading.interfaces.api.ApiControlController.NewWallet;
import com.bottrading.interfaces.api.ApiViews.Strategy;
import com.bottrading.market.domain.Timeframe;
import com.bottrading.shared.domain.ExchangeSimulado;
import com.bottrading.shared.exceptions.ValidationException;
import com.bottrading.shared.utils.CommandParser;
import com.bottrading.shared.utils.PathConfig;
import com.bottrading.strategy.application.port.in.StrategyLifecycleUseCase;
import com.bottrading.strategy.domain.EstadoEstrategia;
import com.bottrading.user.application.port.in.CreateUsuarioUseCase;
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
    private static final int MIN_PASSWORD = 12;

    private final StrategyLifecycleUseCase lifecycle;
    private final WalletManagementUseCase wallets;
    private final GetUsuarioUseCase usuarios;
    private final CreateUsuarioUseCase altaUsuarios;
    private final WalletRepository walletRepo;
    private final ApiQueryService queries;

    public Long crearUsuario(NewUser u) {
        exigir(u.password() != null && u.password().length() >= MIN_PASSWORD,
                "password debe tener al menos " + MIN_PASSWORD + " caracteres");
        return altaUsuarios.registrar(u.nombre(), u.password()).getId();
    }

    public Long crearWallet(NewWallet w) {
        exigir(w.nombre() != null && !w.nombre().isBlank(), "nombre es obligatorio");
        exigir(w.saldo() != null && w.saldo().signum() > 0, "saldo debe ser mayor que cero");
        exigir(w.usuario() != null, "usuario es obligatorio");
        return wallets.crearWalletDePapel(usuarios.obtenerPorNombre(w.usuario()).getId(), w.nombre().trim(), w.saldo());
    }

    public Strategy lanzar(NewStrategy s) {
        exigirEstrategia(s.estrategia());
        exigirTimeframe(s.timeframe());
        exigirRiesgo(s.riesgo());
        List<String> simbolos = simbolos(s.simbolos());
        exigirModelos(s.modelo(), s.estrategia(), s.timeframe(), simbolos);
        ExchangeSimulado exchange = ExchangeSimulado.de(s.exchange());
        exigir(s.walletId() != null, "walletId es obligatorio");
        Wallet wallet = walletRepo.findById(s.walletId())
                .orElseThrow(() -> new ValidationException("no existe la wallet " + s.walletId()));

        Long id = lifecycle.iniciarTradeRT(s.estrategia(), s.modelo(), s.timeframe(), simbolos, false, wallet.getId(),
                s.riesgo(), s.capital(), wallet.getUsuarioId(), exchange);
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

    public Strategy terminar(Long id) {
        ver(id);
        lifecycle.terminarEstrategia(id);
        return enEstado(id, EstadoEstrategia.TERMINADA);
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

    static void exigirEstrategia(String estrategia) {
        exigir(estrategia != null && PathConfig.existeEstrategia(estrategia), "no existe la estrategia " + estrategia);
    }

    static void exigirTimeframe(String timeframe) {
        exigir(timeframe != null && Timeframe.buscar(timeframe).isPresent(), "timeframe no soportado: " + timeframe);
    }

    static void exigirRiesgo(BigDecimal riesgo) {
        exigir(riesgo != null && riesgo.signum() > 0 && riesgo.compareTo(MAX_RISK) <= 0,
                "riesgo debe estar entre 0 (exclusivo) y 0.10");
    }

    static void exigirModelos(String modelo, String estrategia, String timeframe, List<String> simbolos) {
        if (modelo == null) {
            return;
        }
        for (String simbolo : simbolos) {
            PathConfig.motivoParaNoUsarModelo(modelo, estrategia, timeframe, simbolo).ifPresent(motivo -> {
                throw new ValidationException(motivo);
            });
        }
    }

    /** En mayúsculas, sin repetidos y validados: acaban en nombres de fichero y URLs. */
    static List<String> simbolos(List<String> pedidos) {
        exigir(pedidos != null && !pedidos.isEmpty(), "falta el símbolo");
        List<String> simbolos = pedidos.stream().map(x -> x == null ? "" : x.toUpperCase(Locale.ROOT)).distinct().toList();
        for (String simbolo : simbolos) {
            exigir(CommandParser.esSimboloValido(simbolo), "símbolo inválido: " + simbolo);
        }
        return simbolos;
    }

    static void exigir(boolean ok, String error) {
        if (!ok) {
            throw new ValidationException(error);
        }
    }
}
