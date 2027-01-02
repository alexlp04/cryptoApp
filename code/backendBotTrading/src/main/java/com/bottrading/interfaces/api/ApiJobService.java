package com.bottrading.interfaces.api;

import static com.bottrading.interfaces.api.ApiControlService.exigir;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.stereotype.Service;

import com.bottrading.backtesting.application.port.in.ExecuteBacktestUseCase;
import com.bottrading.backtesting.application.port.in.PeticionBacktest;
import com.bottrading.external.application.port.in.ActualizarDatosExternosUseCase;
import com.bottrading.interfaces.api.ApiControlController.NewBacktest;
import com.bottrading.interfaces.api.ApiControlController.NewFetch;
import com.bottrading.interfaces.api.ApiControlController.NewOptimization;
import com.bottrading.interfaces.api.ApiControlController.NewTraining;
import com.bottrading.interfaces.api.ApiViews.Job;
import com.bottrading.interfaces.api.ApiViews.JobState;
import com.bottrading.market.application.port.in.FetchMarketDataUseCase;
import com.bottrading.market.domain.Timeframe;
import com.bottrading.shared.domain.ExchangeSimulado;
import com.bottrading.shared.domain.FechasBacktest;
import com.bottrading.training.application.port.in.OptimizeModelUseCase;
import com.bottrading.training.application.port.in.TrainModelUseCase;

import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Trabajos largos de la API (velas, backtest, entrenar, optimizar): se encolan, se responde al momento con su id y el
 * resultado se consulta después. Van de uno en uno para no quitarle la máquina a las estrategias en marcha.
 */
@Slf4j
@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@RequiredArgsConstructor
public class ApiJobService {

    static final int MAX_PENDING = 10;
    // shortcut: el historial vive en memoria y se pierde al reiniciar; a una tabla si hace falta conservarlo
    static final int MAX_HISTORY = 50;
    private static final BigDecimal DEFAULT_CAPITAL = new BigDecimal("10000");
    private static final int DEFAULT_TRIALS = 100;
    private static final int MAX_TRIALS = 1000;
    private static final int CV_FOLDS = 5;
    private static final double MIN_COMPOSITE = 55.0;
    private static final Set<String> MODELOS = Set.of("random_forest", "xgboost", "lightgbm", "svm",
            "logistic_regression", "neural_network");

    private final FetchMarketDataUseCase fetch;
    private final ExecuteBacktestUseCase backtest;
    private final TrainModelUseCase training;
    private final OptimizeModelUseCase optimization;
    private final ActualizarDatosExternosUseCase datosExternos;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final AtomicLong ids = new AtomicLong();
    private final NavigableMap<Long, Job> jobs = new ConcurrentSkipListMap<>();
    private final Map<Long, Future<?>> futures = new ConcurrentHashMap<>();

    public Job descargar(NewFetch f) {
        List<String> simbolos = ApiControlService.simbolos(f.simbolos());
        int dias = dias(f.timeframe(), f.dias());
        return encolar("velas", simbolos + " " + f.timeframe() + ", " + dias + " días", () -> {
            for (String simbolo : simbolos) {
                fetch.fetchIncremental(simbolo, f.timeframe(), dias, System.currentTimeMillis());
            }
            String velas = "Velas al día: " + simbolos + " en " + f.timeframe();
            Map<String, String> fallos = datosExternos.ponerAlDia();
            if (fallos.isEmpty()) {
                return velas;
            }
            return velas + ". Datos externos sin actualizar: " + fallos.entrySet().stream()
                    .map(e -> e.getKey() + ": " + e.getValue()).sorted().collect(Collectors.joining(", "));
        });
    }

    public Job backtest(NewBacktest b) {
        List<String> simbolos = ApiControlService.simbolos(b.simbolos());
        ApiControlService.exigirEstrategia(b.estrategia());
        ApiControlService.exigirTimeframe(b.timeframe());
        ApiControlService.exigirRiesgo(b.riesgo());
        ApiControlService.exigirModelos(b.modelo(), b.estrategia(), b.timeframe(), simbolos);
        BigDecimal capital = Optional.ofNullable(b.capital()).orElse(DEFAULT_CAPITAL);
        exigir(capital.signum() > 0, "capital debe ser mayor que cero");
        // Antes de encolar: un exchange o unas fechas mal puestas dan 400, no un trabajo fallido.
        PeticionBacktest peticion = new PeticionBacktest(b.estrategia(), b.modelo(), b.timeframe(), simbolos, capital,
                b.riesgo(), ExchangeSimulado.de(b.exchange()), FechasBacktest.leer(b.desde()),
                FechasBacktest.leer(b.hasta()), false, false);
        return encolar("backtest", b.estrategia() + " " + simbolos + " " + b.timeframe(),
                () -> backtest.ejecutarBacktest(peticion));
    }

    public Job entrenar(NewTraining t) {
        String simbolo = exigirEntrenable(t.modelo(), t.estrategia(), t.simbolo());
        int dias = dias(t.timeframe(), t.dias());
        return encolar("entrenar", t.modelo() + " " + simbolo + " " + t.timeframe() + ", " + dias + " días",
                () -> training.entrenarModelo(t.modelo(), t.timeframe(), simbolo, dias,
                        Optional.ofNullable(t.hiperparametros()).orElse(Map.of()), t.estrategia()));
    }

    public Job optimizar(NewOptimization o) {
        String simbolo = exigirEntrenable(o.modelo(), o.estrategia(), o.simbolo());
        exigirOptimizable(o.modelo());
        int dias = dias(o.timeframe(), o.dias());
        int pruebas = Optional.ofNullable(o.pruebas()).orElse(DEFAULT_TRIALS);
        exigir(pruebas > 0 && pruebas <= MAX_TRIALS, "pruebas debe estar entre 1 y " + MAX_TRIALS);
        return encolar("optimizar", o.modelo() + " " + simbolo + " " + o.timeframe() + ", " + pruebas + " pruebas",
                () -> optimization.optimizarHiperparametros(o.modelo(), o.timeframe(), simbolo, dias, o.estrategia(),
                        MIN_COMPOSITE, pruebas, CV_FOLDS));
    }

    /** Los más recientes primero y sin su resultado, que puede ser largo: se pide con {@link #trabajo}. */
    public List<Job> trabajos() {
        return jobs.descendingMap().values().stream()
                .map(j -> new Job(j.id(), j.tipo(), j.detalle(), j.estado(), j.creado(), j.fin(), null)).toList();
    }

    public Optional<Job> trabajo(Long id) {
        return Optional.ofNullable(jobs.get(id));
    }

    /** Interrumpe el trabajo: si estaba en marcha, el puente mata su proceso Python. */
    public Job cancelar(Long id) {
        exigir(jobs.containsKey(id), "no existe el trabajo " + id);
        actualizar(id, JobState.CANCELADO, null);
        Future<?> future = futures.get(id);
        if (future != null) {
            future.cancel(true);
        }
        return jobs.get(id);
    }

    @PreDestroy
    void cerrar() {
        executor.shutdownNow();
    }

    private synchronized Job encolar(String tipo, String detalle, Callable<String> tarea) {
        exigir(jobs.values().stream().filter(j -> !j.estado().fin()).count() < MAX_PENDING,
                "hay " + MAX_PENDING + " trabajos pendientes: espera o cancela alguno");
        long id = ids.incrementAndGet();
        Job job = new Job(id, tipo, detalle, JobState.EN_COLA, Instant.now(), null, null);
        jobs.put(id, job);
        futures.put(id, executor.submit(() -> ejecutar(id, tarea)));
        if (jobs.size() > MAX_HISTORY) { // fuera el más antiguo ya acabado: el que está en marcha puede ser aún más viejo
            jobs.values().stream().filter(j -> j.estado().fin()).findFirst().ifPresent(j -> {
                jobs.remove(j.id());
                futures.remove(j.id());
            });
        }
        return job;
    }

    private void ejecutar(long id, Callable<String> tarea) {
        actualizar(id, JobState.EN_MARCHA, null);
        try {
            String resultado = tarea.call();
            if (resultado != null && resultado.startsWith("Error:")) { // así avisan train y optimize
                fallar(id, resultado, null);
            } else {
                actualizar(id, JobState.TERMINADO, resultado);
            }
        } catch (Exception | Error e) { // un Error sin recoger dejaba el trabajo en marcha para siempre
            fallar(id, e.getMessage(), e);
        }
    }

    /** Quien consulta el trabajo lee el motivo, sin rutas, SQL ni clases: el detalle queda en el log. */
    private void fallar(long id, String motivo, Throwable causa) {
        log.warn("Trabajo {} fallido: {}", id, motivo, causa);
        actualizar(id, JobState.FALLIDO, ApiErrorHandler.publico(motivo, ApiErrorHandler.INTERNO));
    }

    /** Un trabajo acabado ya no cambia: así la cancelación gana al error que provoca la propia interrupción. */
    private void actualizar(long id, JobState estado, String resultado) {
        jobs.computeIfPresent(id, (k, j) -> j.estado().fin() ? j
                : new Job(j.id(), j.tipo(), j.detalle(), estado, j.creado(), estado.fin() ? Instant.now() : null,
                        resultado));
    }

    /** La regresión logística se entrena, pero no tiene hiperparámetros que buscar en engine_optimize.py. */
    private static void exigirOptimizable(String modelo) {
        exigir(!"logistic_regression".equals(modelo), "logistic_regression no se puede optimizar: entrénalo directamente");
    }

    private static String exigirEntrenable(String modelo, String estrategia, String simbolo) {
        exigir(modelo != null && MODELOS.contains(modelo), "modelo debe ser uno de " + MODELOS.stream().sorted().toList());
        ApiControlService.exigirEstrategia(estrategia);
        exigir(simbolo != null, "falta el símbolo");
        return ApiControlService.simbolos(List.of(simbolo)).getFirst();
    }

    /** Días pedidos o los recomendados del timeframe; por encima de su máximo el entrenamiento agota la memoria. */
    private static int dias(String timeframe, Integer pedidos) {
        ApiControlService.exigirTimeframe(timeframe);
        Timeframe politica = Timeframe.parse(timeframe);
        int dias = Optional.ofNullable(pedidos).orElse(politica.diasEntrenamientoPorDefecto());
        exigir(dias > 0 && dias <= politica.maxDiasEntrenamiento(),
                "dias debe estar entre 1 y " + politica.maxDiasEntrenamiento() + " en " + timeframe);
        return dias;
    }
}
