package com.bottrading.external.application;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

import com.bottrading.external.application.port.in.ActualizarDatosExternosUseCase;
import com.bottrading.external.application.port.out.ExternalDataEnginePort;
import com.bottrading.external.application.port.out.ExternalDataEnginePort.Descarga;
import com.bottrading.external.application.port.out.ExternalDataEnginePort.Valor;
import com.bottrading.external.infrastructure.persistence.ExternalDataRepository;
import com.bottrading.external.infrastructure.persistence.ExternalDataRepository.ResumenSerie;
import com.bottrading.external.infrastructure.persistence.ExternalDataRepository.ResumenTitulares;

import lombok.extern.slf4j.Slf4j;

/**
 * Descarga y guarda los datos externos. No lanza: un fallo queda en el log y en {@link #errores()}, y la siguiente
 * pasada lo vuelve a intentar.
 */
@Slf4j
@Service
public class ExternalDataService implements ActualizarDatosExternosUseCase {

    private static final LocalDate PRIMER_DIA = LocalDate.of(2017, 1, 1);
    private static final int DIAS_A_REPASAR = 10;
    /** Lo que, como mínimo, se vuelve a mandar a los motores en marcha tras guardar algo. */
    private static final int DIAS_DE_AVISO = 30;
    private static final Duration SIN_REPETIR = Duration.ofHours(1);
    private static final int LARGO_MOTIVO = 200;
    /** Los nombres de {@code RETRASO_DIAS} en external_data.py. */
    static final Set<String> SERIES = Set.of("miedo_codicia", "visitas_wikipedia", "funding", "mvrv",
            "direcciones_activas", "entradas_exchanges", "salidas_exchanges", "stablecoins", "vix", "dolar");

    private final ExternalDataEnginePort motor;
    private final ExternalDataRepository repositorio;
    private final boolean activo;
    private final Clock reloj;
    private final ApplicationEventPublisher eventos;

    private volatile Map<String, String> erroresSeries = Map.of();
    private volatile Map<String, String> erroresTitulares = Map.of();
    /** Cuándo acabó la última descarga de series, si fue sin errores; si no, {@code null}. Bajo {@code this}. */
    private Instant ultimaSinErrores;

    @Autowired
    public ExternalDataService(ExternalDataEnginePort motor, ExternalDataRepository repositorio,
            @Value("${cryptoapp.external-data:false}") boolean activo, ApplicationEventPublisher eventos) {
        this(motor, repositorio, activo, Clock.systemUTC(), eventos);
    }

    ExternalDataService(ExternalDataEnginePort motor, ExternalDataRepository repositorio, boolean activo,
            Clock reloj, ApplicationEventPublisher eventos) {
        this.eventos = eventos;
        this.motor = motor;
        this.repositorio = repositorio;
        this.activo = activo;
        this.reloj = reloj;
    }

    /**
     * Desde 10 días antes del último valor de la serie más atrasada, o todo el histórico si alguna no tiene ni una
     * fila. Nunca hay dos a la vez: la que llega con otra en marcha espera.
     */
    public synchronized void descargarSeries() {
        AtomicReference<LocalDate> nuevosDesde = new AtomicReference<>();
        erroresSeries = descargar("series", this::pedirSeries, d -> {
            int nuevos = repositorio.guardarValores(d.valores(), reloj.millis());
            log.info("Datos externos: {} valores nuevos", nuevos);
            if (nuevos > 0) {
                nuevosDesde.set(desdeDeAviso(d.valores()));
            }
        }, erroresSeries);
        ultimaSinErrores = erroresSeries.isEmpty() ? reloj.instant() : null;
        // Aquí y no al guardar: la transacción ya está confirmada.
        if (nuevosDesde.get() != null) {
            avisar(nuevosDesde.get());
        }
    }

    @Override
    public synchronized Map<String, String> ponerAlDia() {
        // Cancelado mientras esperaba su turno: la interrupción sigue puesta para quien lo canceló.
        if (Thread.currentThread().isInterrupted()) {
            return erroresSeries;
        }
        if (ultimaSinErrores == null
                || Duration.between(ultimaSinErrores, reloj.instant()).compareTo(SIN_REPETIR) >= 0) {
            descargarSeries();
        }
        return erroresSeries;
    }

    /** Los últimos 30 días, o desde antes si la descarga ha rellenado un hueco más largo. */
    private LocalDate desdeDeAviso(List<Valor> valores) {
        LocalDate habitual = LocalDate.now(reloj).minusDays(DIAS_DE_AVISO);
        return valores.stream().map(Valor::fecha).filter(f -> f.isBefore(habitual))
                .min(LocalDate::compareTo).orElse(habitual);
    }

    private void avisar(LocalDate desde) {
        try {
            eventos.publishEvent(new DatosExternosActualizados(desde));
        } catch (RuntimeException e) {
            log.warn("No se pudo avisar de los datos externos nuevos: {}", e.getMessage());
        }
    }

    public void descargarTitulares() {
        erroresTitulares = descargar("titulares", motor::descargarTitulares,
                d -> repositorio.guardarTitulares(d.titulares(), reloj.millis()),
                erroresTitulares);
    }

    private Descarga pedirSeries() {
        return motor.descargarSeries(primerDiaAPedir(), LocalDate.now(reloj));
    }

    private LocalDate primerDiaAPedir() {
        Map<String, LocalDate> ultimas = repositorio.ultimaFechaPorSerie();
        if (!ultimas.keySet().containsAll(SERIES)) {
            return PRIMER_DIA;
        }
        LocalDate masAtrasada = SERIES.stream().map(ultimas::get).min(LocalDate::compareTo).orElseThrow();
        return masAtrasada.minusDays(DIAS_A_REPASAR);
    }

    /** Devuelve los errores que quedan vigentes tras esta pasada. */
    private static Map<String, String> descargar(String tipo, Supplier<Descarga> pedir, Consumer<Descarga> guardar,
            Map<String, String> anteriores) {
        Descarga descarga;
        try {
            descarga = pedir.get();
        } catch (RuntimeException e) {
            String motivo = String.valueOf(e.getMessage());
            log.warn("No se pudieron descargar los datos externos ({}): {}", tipo, motivo);
            // No se sabe nada de cada fuente: sus errores siguen.
            return conFallo(anteriores, tipo, motivo.substring(0, Math.min(motivo.length(), LARGO_MOTIVO)));
        }
        try {
            guardar.accept(descarga);
        } catch (RuntimeException e) {
            // Sin el mensaje: el de la base puede citar el texto de un titular.
            log.warn("No se pudieron guardar los datos externos ({}): {}", tipo, e.getClass().getSimpleName());
            return conFallo(descarga.errores(), tipo, "no se pudo guardar en la base de datos");
        }
        descarga.errores().forEach((fuente, motivo) -> log.warn("Datos externos, falló {}: {}", fuente, motivo));
        return Map.copyOf(descarga.errores());
    }

    private static Map<String, String> conFallo(Map<String, String> errores, String tipo, String motivo) {
        Map<String, String> todos = new HashMap<>(errores);
        todos.put(tipo, motivo);
        return Map.copyOf(todos);
    }

    public boolean activo() {
        return activo;
    }

    public Map<String, String> errores() {
        Map<String, String> todos = new HashMap<>(erroresSeries);
        todos.putAll(erroresTitulares);
        return todos;
    }

    public List<ResumenSerie> series() {
        return repositorio.resumenSeries();
    }

    public List<ResumenTitulares> titulares() {
        return repositorio.resumenTitulares();
    }
}
