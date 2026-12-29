package com.bottrading.interfaces.api;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.bottrading.interfaces.api.ApiViews.Strategy;
import com.bottrading.shared.exceptions.ValidationException;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Operaciones de paper trading. {@link ApiTokenFilter} exige el token de control para cualquier cosa que no sea GET.
 * Fuera a propósito: el modo real (no existe) y terminar una estrategia, que liquida sus posiciones y se hace en la CLI.
 */
@Slf4j
@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class ApiControlController {

    public record NewWallet(String usuario, String nombre, BigDecimal saldo) {
    }

    public record NewStrategy(String estrategia, String modelo, String timeframe, List<String> simbolos, Long walletId,
            BigDecimal capital, BigDecimal riesgo) {
    }

    private final ApiControlService control;

    @PostMapping("/wallets")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Long> createWallet(@RequestBody NewWallet wallet) {
        return Map.of("id", control.crearWallet(wallet));
    }

    @PostMapping("/strategies")
    @ResponseStatus(HttpStatus.CREATED)
    public Strategy launch(@RequestBody NewStrategy strategy) {
        return control.lanzar(strategy);
    }

    @PostMapping("/strategies/{id}/stop")
    public Strategy stop(@PathVariable Long id) {
        return control.parar(id);
    }

    @PostMapping("/strategies/{id}/start")
    public Strategy start(@PathVariable Long id) {
        return control.reanudar(id);
    }

    /** Un dato inválido se explica: quien llama ya está autenticado. */
    @ExceptionHandler({ValidationException.class, IllegalArgumentException.class})
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> invalid(RuntimeException e) {
        log.warn("Operación rechazada por la API: {}", e.getMessage());
        return Map.of("error", String.valueOf(e.getMessage()));
    }
}
