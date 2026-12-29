package com.bottrading.external.application;

import java.time.Clock;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.bottrading.external.application.port.out.ExternalDataEnginePort;
import com.bottrading.external.application.port.out.ExternalDataEnginePort.Descarga;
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
public class ExternalDataService {

    private static final LocalDate PRIMER_DIA = LocalDate.of(2017, 1, 1);
    private static final int DIAS_A_REPASAR = 10;
    private static final int LARGO_MOTIVO = 200;
    /** Los nombres de {@code RETRASO_DIAS} en external_data.py. */
    static final Set<String> SERIES = Set.of("miedo_codicia", "visitas_wikipedia", "funding", "mvrv",
            "direcciones_activas", "entradas_exchanges", "salidas_exchanges", "stablecoins", "vix", "dolar");

    private final ExternalDataEnginePort motor;
    private final ExternalDataRepository repositorio;
    private final boolean activo;
    private final Clock reloj;

    private volatile Map<String, String> erroresSeries = Map.of();
    private volatile Map<String, String> erroresTitulares = Map.of();

    @Autowired
    public ExternalDataService(ExternalDataEnginePort motor, ExternalDataRepository repositorio,
            @Value("${cryptoapp.external-data:false}") boolean activo) {
        this(motor, repositorio, activo, Clock.systemUTC());
    }

    ExternalDataService(ExternalDataEnginePort motor, ExternalDataRepository repositorio, boolean activo,
            Clock reloj) {
        this.motor = motor;
        this.repositorio = repositorio;
        this.activo = activo;
        this.reloj = reloj;
    }

    /** Todo el histórico mientras alguna serie no tenga ni una fila; después, los últimos 10 días. */
    public void descargarSeries() {
        erroresSeries = descargar("series", this::pedirSeries,
                d -> log.info("Datos externos: {} valores nuevos",
                        repositorio.guardarValores(d.valores(), reloj.millis())),
                erroresSeries);
    }

    public void descargarTitulares() {
        erroresTitulares = descargar("titulares", motor::descargarTitulares,
                d -> repositorio.guardarTitulares(d.titulares(), reloj.millis()),
                erroresTitulares);
    }

    private Descarga pedirSeries() {
        LocalDate hoy = LocalDate.now(reloj);
        boolean hayDeTodas = repositorio.nombresGuardados().containsAll(SERIES);
        return motor.descargarSeries(hayDeTodas ? hoy.minusDays(DIAS_A_REPASAR) : PRIMER_DIA, hoy);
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
