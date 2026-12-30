package com.bottrading.trading.application.port.out;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Lo que la app necesita de un exchange, en pares contra el euro (base "BTC" = BTC/EUR). Todas las
 * implementaciones se comportan igual: cambiar de exchange es solo cambiar el fichero de claves.
 *
 * <p>El id de cada orden lo pone quien llama y debe guardarlo antes de enviarla: si la respuesta se pierde
 * ({@code ExchangeException.isIncierta()}), con él se averigua si la orden existe. Repetir un id no está
 * prohibido por los exchanges: antes de reintentar hay que {@link #buscar}.
 */
public interface ExchangePort {

    /** Conecta con el exchange del fichero de claves. */
    @FunctionalInterface
    interface Conexion {
        ExchangePort conectar();
    }

    String nombre();

    Reglas reglas(String base);

    /** Último precio al que se ha negociado. */
    BigDecimal precio(String base);

    /** Saldo libre (sin lo retenido en órdenes) por moneda. */
    Map<String, BigDecimal> saldos();

    /** Compra a mercado gastando {@code euros}. */
    Orden comprar(String base, BigDecimal euros, UUID id);

    /** Vende a mercado {@code unidades}. */
    Orden vender(String base, BigDecimal unidades, UUID id);

    /** Deja en el exchange una venta que salta si el precio baja a {@code precio}. */
    Orden ponerStop(String base, BigDecimal unidades, BigDecimal precio, UUID id);

    Optional<Orden> buscar(String base, UUID id);

    /** Cancela una orden abierta. Lo ya ejecutado no se deshace: hay que volver a {@link #buscar}la. */
    void cancelar(String base, UUID id);

    /** Mínimos y precisión del mercado; {@code tick} es el salto mínimo de precio. */
    record Reglas(BigDecimal minUnidades, BigDecimal minEuros, int decimales, BigDecimal tick) {
    }

    enum Estado {
        ABIERTA, EJECUTADA, CANCELADA
    }

    /**
     * {@code unidades} y {@code euros} son lo ejecutado de verdad, también si se quedó a medias. {@code hora} es la
     * última actualización de la orden, o nula si el exchange no la da.
     */
    record Orden(UUID id, Estado estado, BigDecimal unidades, BigDecimal euros, BigDecimal comision,
            String monedaComision, Instant hora) {
    }
}
