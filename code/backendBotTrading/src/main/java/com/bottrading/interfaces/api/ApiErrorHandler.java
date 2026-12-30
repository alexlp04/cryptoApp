package com.bottrading.interfaces.api;

import java.util.Map;
import java.util.regex.Pattern;

import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

import com.bottrading.shared.exceptions.DataFetchException;
import com.bottrading.shared.exceptions.EnvironmentConfigException;
import com.bottrading.shared.exceptions.ExchangeException;
import com.bottrading.shared.exceptions.StrategyExecutionException;
import com.bottrading.shared.exceptions.ValidationException;

import lombok.extern.slf4j.Slf4j;

/**
 * Todo fallo de la API sale como {@code {"error": "..."}}. Quien llama ya está autenticado y puede leer el motivo,
 * pero ningún mensaje lleva rutas, SQL ni trazas: el detalle queda en el log.
 */
@Slf4j
@RestControllerAdvice
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class ApiErrorHandler extends ResponseEntityExceptionHandler {

    static final String INTERNO = "Error interno: mira los logs";
    private static final String NO_VALIDA = "Petición no válida";

    /** Una ruta absoluta (no «BTC/EUR»), una sentencia SQL o el nombre de una clase de Java. */
    private static final Pattern DETALLE_INTERNO = Pattern.compile(
            "(?<![\\w.])~?/[\\w.-]+|[A-Za-z]:\\\\"
                    + "|(?i:\\b(select\\b.+\\bfrom|insert into|update\\b.+\\bset|delete from)\\b)"
                    + "|\\b(java|org|com)\\.[a-z]+\\.");

    /** Un dato inválido: no se ha hecho nada. */
    @ExceptionHandler({ValidationException.class, IllegalArgumentException.class})
    public ResponseEntity<Object> invalida(RuntimeException e) {
        log.warn("Operación rechazada por la API: {}", e.getMessage());
        return respuesta(HttpStatus.BAD_REQUEST, publico(e.getMessage(), NO_VALIDA));
    }

    /** Binance o el exchange no responden: se puede reintentar. */
    @ExceptionHandler({DataFetchException.class, ExchangeException.class})
    public ResponseEntity<Object> noDisponible(RuntimeException e) {
        log.warn("Operación no realizada: {}", e.getMessage());
        return respuesta(HttpStatus.SERVICE_UNAVAILABLE, publico(e.getMessage(), "El servicio externo no responde"));
    }

    /** Fallos nuestros que ya traen una explicación para el usuario. */
    @ExceptionHandler({StrategyExecutionException.class, EnvironmentConfigException.class})
    public ResponseEntity<Object> explicado(RuntimeException e) {
        log.error("Fallo en la API: {}", e.getMessage(), e);
        return respuesta(HttpStatus.INTERNAL_SERVER_ERROR, publico(e.getMessage(), INTERNO));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Object> inesperado(Exception e) {
        log.error("Fallo inesperado en la API", e);
        return respuesta(HttpStatus.INTERNAL_SERVER_ERROR, INTERNO);
    }

    /** Lo que detecta Spring (JSON roto, ruta o método que no existen) y las {@link ResponseStatusException}. */
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception e, Object body, HttpHeaders headers,
            HttpStatusCode status, WebRequest request) {
        String texto;
        if (e instanceof ResponseStatusException propia && propia.getReason() != null) {
            texto = propia.getReason();
        } else if (status.value() == HttpStatus.NOT_FOUND.value()) {
            texto = "La ruta no existe";
        } else if (status.value() == HttpStatus.BAD_REQUEST.value()) {
            texto = "Petición mal formada: revisa el JSON y los parámetros";
        } else if (status.is5xxServerError()) {
            log.error("Fallo inesperado en la API", e);
            texto = INTERNO;
        } else {
            texto = NO_VALIDA;
        }
        return ResponseEntity.status(status).headers(headers).body(Map.of("error", texto));
    }

    private static ResponseEntity<Object> respuesta(HttpStatus status, String texto) {
        return ResponseEntity.status(status).body(Map.of("error", texto));
    }

    /** El mensaje, salvo que enseñe algo interno. */
    static String publico(String mensaje, String generico) {
        return mensaje == null || DETALLE_INTERNO.matcher(mensaje).find() ? generico : mensaje;
    }
}
