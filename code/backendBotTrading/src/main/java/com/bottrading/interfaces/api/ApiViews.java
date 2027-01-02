package com.bottrading.interfaces.api;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import com.bottrading.external.infrastructure.persistence.ExternalDataRepository.ResumenSerie;
import com.bottrading.external.infrastructure.persistence.ExternalDataRepository.ResumenTitulares;

/** Lo que la API devuelve: copias planas de las entidades, sin exponer su modelo JPA. */
public final class ApiViews {

    private ApiViews() {
    }

    public record Health(String status) {
    }

    /**
     * Estado detallado: ACTIVAS en base de datos, las que no tienen proceso vivo, sus monedas sin datos y las que
     * debían reanudarse solas y no han arrancado. Aparte, lo que no cambia {@code status}: las series externas que le
     * faltan a cada una (no puede comprar, pero lo abierto sigue vigilado), la última copia de la base (null si no
     * hay) y si se ha atrasado.
     */
    public record Status(String status, List<Long> activas, List<Long> sinProceso,
            Map<Long, List<String>> sinDatos, Map<Long, List<String>> sinExternos, List<Long> sinArrancar,
            Instant ultimaCopia, boolean copiaAtrasada) {
    }

    public record Strategy(Long id, String nombre, String modelo, String estado, String timeframe, List<String> simbolos,
            BigDecimal capitalAsignado, BigDecimal capitalReservado, BigDecimal capitalComprometido,
            BigDecimal riesgoAbierto, BigDecimal riskPerTrade, boolean real, Long usuarioId, Long walletId,
            long posicionesAbiertas, String exchange) {
    }

    public record Position(Long id, String simbolo, String lado, boolean abierta, BigDecimal precioEntrada,
            BigDecimal unidades, BigDecimal margen, BigDecimal stopLoss, BigDecimal takeProfit, BigDecimal riesgo,
            BigDecimal precioSalida, BigDecimal pnl, BigDecimal comisiones, Instant apertura, Instant cierre) {
    }

    public record LedgerLine(Long id, Long walletId, Long estrategiaId, String tipo, BigDecimal importe,
            BigDecimal saldoTras, String referencia, Instant fecha) {
    }

    public record Wallet(Long id, String nombre, Long usuarioId, String tipo, boolean activa, BigDecimal balanceReal,
            BigDecimal balanceDisponible) {
    }

    /** Estado de un trabajo largo; {@code fin} dice si ya no va a cambiar. */
    public enum JobState {
        EN_COLA, EN_MARCHA, TERMINADO, FALLIDO, CANCELADO;

        boolean fin() {
            return this != EN_COLA && this != EN_MARCHA;
        }
    }

    /** {@code resultado}: lo que devolvió el motor (JSON o texto), o el motivo del fallo. */
    public record Job(long id, String tipo, String detalle, JobState estado, Instant creado, Instant fin,
            String resultado) {
    }

    /** Estrategias que se pueden lanzar y ficheros de modelos entrenados. */
    public record Catalog(List<String> estrategias, List<String> modelos) {
    }

    /** Datos externos guardados. De los titulares, solo cuántos hay: su texto no sale de la base de datos. */
    public record External(boolean activo, List<ResumenSerie> series, List<ResumenTitulares> titulares,
            Map<String, String> errores) {
    }

    /** Un punto de la curva de resultados: PnL neto de una operación cerrada y el acumulado hasta ella. */
    public record PnlPoint(Instant cierre, BigDecimal pnl, BigDecimal acumulado) {
    }

    public record Pnl(long operaciones, long ganadas, long perdidas, BigDecimal pnlTotal, BigDecimal comisiones,
            List<PnlPoint> serie) {
    }
}
