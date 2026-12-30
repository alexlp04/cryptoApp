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

import com.bottrading.interfaces.api.ApiViews.Job;
import com.bottrading.interfaces.api.ApiViews.Strategy;
import com.bottrading.shared.exceptions.DataFetchException;
import com.bottrading.shared.exceptions.ExchangeException;
import com.bottrading.shared.exceptions.ValidationException;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Operaciones de paper trading y trabajos largos (se encolan: ver {@link ApiJobService}). {@link ApiTokenFilter} exige el token de control para cualquier cosa que no sea GET.
 * Fuera a propósito: el modo real, que no existe.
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

    public record NewUser(String nombre, String password) {
        @Override
        public String toString() { // que la contraseña no acabe en un log
            return "NewUser[" + nombre + "]";
        }
    }

    public record NewFetch(List<String> simbolos, String timeframe, Integer dias) {
    }

    public record NewBacktest(String estrategia, String modelo, String timeframe, List<String> simbolos,
            BigDecimal capital, BigDecimal riesgo) {
    }

    public record NewTraining(String modelo, String estrategia, String timeframe, String simbolo, Integer dias,
            Map<String, Object> hiperparametros) {
    }

    public record NewOptimization(String modelo, String estrategia, String timeframe, String simbolo, Integer dias,
            Integer pruebas) {
    }

    private final ApiControlService control;
    private final ApiJobService jobs;

    @PostMapping("/users")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Long> createUser(@RequestBody NewUser user) {
        return Map.of("id", control.crearUsuario(user));
    }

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

    /** Definitivo: liquida las posiciones abiertas y devuelve los fondos a la wallet. */
    @PostMapping("/strategies/{id}/terminate")
    public Strategy terminate(@PathVariable Long id) {
        return control.terminar(id);
    }

    @PostMapping("/jobs/fetch")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Job fetch(@RequestBody NewFetch fetch) {
        return jobs.descargar(fetch);
    }

    @PostMapping("/jobs/backtest")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Job backtest(@RequestBody NewBacktest backtest) {
        return jobs.backtest(backtest);
    }

    @PostMapping("/jobs/train")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Job train(@RequestBody NewTraining training) {
        return jobs.entrenar(training);
    }

    @PostMapping("/jobs/optimize")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Job optimize(@RequestBody NewOptimization optimization) {
        return jobs.optimizar(optimization);
    }

    @PostMapping("/jobs/{id}/cancel")
    public Job cancel(@PathVariable Long id) {
        return jobs.cancelar(id);
    }

    /** Un dato inválido se explica: quien llama ya está autenticado. */
    @ExceptionHandler({ValidationException.class, IllegalArgumentException.class})
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> invalid(RuntimeException e) {
        log.warn("Operación rechazada por la API: {}", e.getMessage());
        return Map.of("error", String.valueOf(e.getMessage()));
    }

    /** Binance no responde: no se ha cambiado nada y se puede reintentar. */
    @ExceptionHandler({DataFetchException.class, ExchangeException.class})
    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    public Map<String, String> unavailable(RuntimeException e) {
        log.warn("Operación no realizada: {}", e.getMessage());
        return Map.of("error", String.valueOf(e.getMessage()));
    }
}
