package com.bottrading.trading.application;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

import com.bottrading.shared.domain.ExchangeSimulado;
import com.bottrading.shared.exceptions.ExchangeException;
import com.bottrading.shared.exceptions.ValidationException;
import com.bottrading.trading.application.port.out.ExchangePort;
import com.bottrading.trading.application.port.out.ExchangePort.Estado;
import com.bottrading.trading.application.port.out.ExchangePort.Orden;

import lombok.extern.slf4j.Slf4j;

/**
 * Compra, pone el stop, lo cancela y vende con dinero real, comprobando cada respuesta del exchange.
 *
 * <p>Pase lo que pase después de comprar, se acaba intentando retirar el stop y vender lo comprado, y nunca más que
 * eso: las monedas que el usuario ya tenía no se tocan. Sirve para una sola ejecución.
 */
@Slf4j
public final class PruebaExchange {

    public static final BigDecimal MAXIMO = new BigDecimal("10");

    private static final String EURO = "EUR";
    private static final int CONSULTAS = 10;
    private static final int INTENTOS = 3;
    private static final long ESPERA_MS = 500;
    private static final BigDecimal SOBRE_EL_MINIMO = new BigDecimal("1.3");
    private static final BigDecimal SOBRE_EL_IMPORTE = new BigDecimal("1.01");
    private static final BigDecimal PRECIO_STOP = new BigDecimal("0.90");
    private static final BigDecimal MARGEN_PRECIO = new BigDecimal("0.02");
    private static final BigDecimal MARGEN_UNIDADES = new BigDecimal("0.0005");
    private static final BigDecimal MARGEN_EUROS = new BigDecimal("0.01");
    private static final BigDecimal CASI_TODO = new BigDecimal("0.9");

    public record Plan(BigDecimal euros, BigDecimal costeAproximado) {
    }

    private final ExchangePort exchange;
    private final String base;
    private final Consumer<String> salida;
    private final long esperaMs;
    private final List<String> enviadas = new ArrayList<>();
    private final List<Orden> ventas = new ArrayList<>();

    private boolean todoBien = true;
    private boolean interrumpida;
    private ExchangePort.Reglas reglas;
    private BigDecimal eurosAntes;
    /** Lo leído de verdad tras confirmar la compra; nulo si no se confirmó o no se pudo leer. */
    private BigDecimal eurosTrasCompra;
    private BigDecimal monedasAntes;
    /** Lo que ha entrado en la cuenta por la compra de la prueba: el tope de lo que se puede vender. */
    private BigDecimal recibidas = BigDecimal.ZERO;
    private BigDecimal vendidas = BigDecimal.ZERO;
    private BigDecimal precioDeCompra;
    private UUID idCompra;
    /** El stop que puede estar en el exchange; nulo si no se envió o lo rechazó. */
    private UUID idStop;
    /** El stop ya cancelado o ejecutado; nulo mientras no conste que ha dejado de estar abierto. */
    private Orden stopCerrado;

    public PruebaExchange(ExchangePort exchange, String base, Consumer<String> salida) {
        this(exchange, base, salida, ESPERA_MS);
    }

    PruebaExchange(ExchangePort exchange, String base, Consumer<String> salida, long esperaMs) {
        this.exchange = exchange;
        this.base = base;
        this.salida = salida;
        this.esperaMs = esperaMs;
    }

    // ---------------------------------------------------------------- antes de gastar

    /** Solo lee. */
    public Plan preparar() {
        ExchangePort.Reglas minimos = exchange.reglas(base);
        BigDecimal minimo = minimos.minEuros().max(minimos.minUnidades().multiply(exchange.precio(base)));
        BigDecimal euros = minimo.multiply(SOBRE_EL_MINIMO).setScale(2, RoundingMode.CEILING);
        if (euros.compareTo(MAXIMO) > 0) {
            throw new ValidationException("La prueba con " + base + " necesitaría " + euros(euros)
                    + " EUR y el máximo es " + euros(MAXIMO) + " EUR");
        }
        BigDecimal libres = exchange.saldos().getOrDefault(EURO, BigDecimal.ZERO);
        BigDecimal necesarios = euros.multiply(SOBRE_EL_IMPORTE);
        if (libres.compareTo(necesarios) < 0) {
            throw new ValidationException("Hay " + euros(libres) + " EUR libres y hacen falta "
                    + euros(necesarios) + " EUR");
        }
        BigDecimal coste = euros.multiply(comision()).multiply(BigDecimal.valueOf(2));
        return new Plan(euros, coste);
    }

    // ---------------------------------------------------------------- la prueba

    /** @return true si todo salió bien y no quedan monedas de la prueba */
    public boolean ejecutar(Plan plan) {
        BigDecimal precio;
        try {
            reglas = exchange.reglas(base);
            precio = exchange.precio(base);
            Map<String, BigDecimal> saldos = exchange.saldos();
            eurosAntes = saldos.getOrDefault(EURO, BigDecimal.ZERO);
            monedasAntes = saldos.getOrDefault(base, BigDecimal.ZERO);
        } catch (RuntimeException e) {
            log.error("Prueba del exchange: no se pudo empezar", e);
            salida.accept("No se pudo empezar (" + e.getMessage() + "). No se ha enviado ninguna orden.");
            return false;
        }
        try {
            if (comprar(plan.euros(), precio)) {
                probarStop();
            }
        } catch (RuntimeException e) {
            fallo("la prueba se ha cortado", e);
        }
        try {
            return terminar();
        } finally {
            if (interrumpida) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** @return true si la compra está confirmada y se puede seguir con el stop */
    private boolean comprar(BigDecimal euros, BigDecimal precio) {
        salida.accept("1. Comprar " + euros(euros) + " EUR de " + base);
        idCompra = UUID.randomUUID();
        Orden compra;
        try {
            compra = enviar("compra", idCompra, () -> exchange.comprar(base, euros, idCompra));
        } catch (RuntimeException e) {
            fallo("la compra ha fallado", e);
            if (rechazo(e)) {
                idCompra = null;
                return false;
            }
            compra = esperarOrden(idCompra, PruebaExchange::cerrada);
        }
        if (compra != null && !cerrada(compra)) {
            compra = esperarOrden(idCompra, PruebaExchange::cerrada);
            if (!cerrada(compra)) {
                cancelar(idCompra); // a mercado y sin llenarse: que no compre más tarde
                compra = esperarOrden(idCompra, PruebaExchange::cerrada);
            }
        }
        if (compra == null || !cerrada(compra)) {
            compraSegunElSaldo(euros, precio);
            return false;
        }
        if (compra.unidades().signum() <= 0) {
            comprobar("la compra acaba ejecutada", false, "EJECUTADA", compra.estado() + " sin nada comprado");
            idCompra = null;
            return false;
        }
        recibidas = RealTradingService.unidadesRecibidas(base, compra);
        precioDeCompra = compra.euros().divide(compra.unidades(), 8, RoundingMode.HALF_UP);
        comprobarCompra(compra, euros, precio);
        return true;
    }

    /** La orden no aparece: lo comprado es lo que haya subido el saldo. La compra no se repite. */
    private void compraSegunElSaldo(BigDecimal euros, BigDecimal precio) {
        comprobar("la compra acaba ejecutada", false, "EJECUTADA", "no se puede confirmar");
        BigDecimal libres = esperarSaldo(base, saldo -> saldo.compareTo(monedasAntes) > 0);
        if (libres != null) {
            // Nunca más de lo que daban esos euros: el saldo puede subir por otra cosa.
            BigDecimal tope = euros.divide(precio, 8, RoundingMode.DOWN).multiply(BigDecimal.ONE.add(MARGEN_PRECIO));
            recibidas = libres.subtract(monedasAntes).max(BigDecimal.ZERO).min(tope);
        }
    }

    private void comprobarCompra(Orden compra, BigDecimal euros, BigDecimal precio) {
        comprobar("la compra acaba ejecutada", compra.estado() == Estado.EJECUTADA, "EJECUTADA", compra.estado());
        comprobar("no gasta más de lo pedido", compra.euros().compareTo(euros) <= 0,
                "como mucho " + euros(euros) + " EUR", euros(compra.euros()) + " EUR");
        BigDecimal desvio = precioDeCompra.subtract(precio).abs();
        comprobar("el precio está a menos de un 2 % del que daba el exchange",
                desvio.compareTo(precio.multiply(MARGEN_PRECIO)) < 0, euros(precio), euros(precioDeCompra));
        String moneda = compra.monedaComision();
        comprobar("la comisión viene en EUR o en " + base,
                EURO.equalsIgnoreCase(moneda) || base.equalsIgnoreCase(moneda), "EUR o " + base, moneda);
        comprobarSaldo("las monedas suben lo que calcula la app", base, monedasAntes.add(recibidas),
                compra.unidades().multiply(MARGEN_UNIDADES));
        BigDecimal pagado = EURO.equalsIgnoreCase(moneda) ? compra.euros().add(compra.comision()) : compra.euros();
        eurosTrasCompra = comprobarSaldo("los euros bajan lo que calcula la app", EURO,
                eurosAntes.subtract(pagado), MARGEN_EUROS);
    }

    private void probarStop() {
        BigDecimal precio = precioDeCompra.multiply(PRECIO_STOP);
        salida.accept("2. Poner el stop a " + euros(precio) + " EUR");
        idStop = UUID.randomUUID();
        try {
            enviar("stop", idStop, () -> exchange.ponerStop(base, recibidas, precio, idStop));
        } catch (RuntimeException e) {
            fallo("el stop ha fallado", e);
            if (rechazo(e)) {
                idStop = null;
                return;
            }
        }
        Orden stop = esperarOrden(idStop, orden -> true);
        boolean abierto = stop != null && stop.estado() == Estado.ABIERTA;
        comprobar("el stop se encuentra por su id y está abierto", abierto, "ABIERTA", estado(stop));
        if (!abierto) {
            return;
        }
        comprobarSaldo("las monedas del stop dejan de estar libres", base, monedasAntes, restos());

        salida.accept("3. Cancelar el stop");
        cancelar(idStop);
        Orden cancelado = esperarOrden(idStop, PruebaExchange::cerrada);
        boolean sinVender = cancelado != null && cancelado.estado() == Estado.CANCELADA
                && cancelado.unidades().signum() == 0;
        comprobar("el stop sale cancelado y sin vender nada", sinVender, "CANCELADA con 0", estado(cancelado));
        if (cancelado != null && cerrada(cancelado)) {
            stopCerrado = cancelado;
        }
        comprobarSaldo("las monedas vuelven a estar libres", base, monedasAntes.add(recibidas), restos());
    }

    // ---------------------------------------------------------------- acabar sin monedas

    private boolean terminar() {
        if (idCompra != null) {
            retirarStop();
            vender();
        }
        BigDecimal quedan = idCompra == null ? BigDecimal.ZERO : monedasQueQuedan();
        boolean sinMonedas = quedan.compareTo(restos()) < 0;
        resumen(quedan, sinMonedas);
        return todoBien && sinMonedas;
    }

    /** Un stop abierto retiene las monedas, y podría vender más adelante: se cancela antes de vender. */
    private void retirarStop() {
        if (idStop == null) {
            return;
        }
        for (int i = 0; i < INTENTOS && stopCerrado == null; i++) {
            Orden stop = esperarOrden(idStop, orden -> true);
            if (stop == null || !cerrada(stop)) {
                cancelar(idStop);
                stop = esperarOrden(idStop, PruebaExchange::cerrada);
            }
            if (stop != null && cerrada(stop)) {
                stopCerrado = stop;
            }
        }
        if (stopCerrado == null) {
            comprobar("el stop queda retirado", false, "cancelado", "no consta");
            salida.accept("El stop " + idStop + " puede seguir puesto: míralo en la web de " + exchange.nombre());
        } else if (stopCerrado.unidades().signum() > 0) {
            comprobar("el stop no se ejecuta", false, "nada vendido", unidades(stopCerrado.unidades()) + " " + base);
            salida.accept("El stop ha saltado y ha vendido " + unidades(stopCerrado.unidades()) + " " + base);
            ventas.add(stopCerrado);
        }
    }

    private void vender() {
        if (pendiente().compareTo(unidadMinima()) < 0) {
            return;
        }
        salida.accept("4. Vender lo comprado");
        boolean ejecutada = false;
        String resultado = "sin confirmar";
        for (int i = 0; i < INTENTOS && !ejecutada && pendiente().compareTo(unidadMinima()) >= 0; i++) {
            BigDecimal cantidad = cantidadAVender();
            if (cantidad.compareTo(unidadMinima()) < 0) {
                resultado = "no hay monedas libres que vender";
                break;
            }
            UUID id = UUID.randomUUID();
            Orden venta;
            try {
                venta = enviar("venta", id, () -> exchange.vender(base, cantidad, id));
            } catch (RuntimeException e) {
                fallo("la venta ha fallado", e);
                if (rechazo(e)) {
                    pausa();
                    continue;
                }
                venta = esperarOrden(id, PruebaExchange::cerrada);
            }
            if (venta != null && !cerrada(venta)) {
                venta = esperarOrden(id, PruebaExchange::cerrada);
            }
            if (venta == null) {
                decidirPorElSaldo(cantidad);
                break; // reenviarla a ciegas podría vender dos veces
            }
            if (!cerrada(venta)) {
                break; // sigue viva en el exchange
            }
            ventas.add(venta);
            vendidas = vendidas.add(venta.unidades());
            ejecutada = venta.estado() == Estado.EJECUTADA;
        }
        comprobar("la venta acaba ejecutada", ejecutada, "EJECUTADA", resultado);
    }

    /** Lo que falta por vender, sin pasar de lo que el saldo ha subido desde antes de empezar. */
    private BigDecimal cantidadAVender() {
        BigDecimal pendiente = pendiente();
        BigDecimal esperado = monedasAntes.add(pendiente).subtract(restos());
        BigDecimal libres = esperarSaldo(base, saldo -> saldo.compareTo(esperado) >= 0);
        if (libres != null) {
            return libres.subtract(monedasAntes).max(BigDecimal.ZERO).min(pendiente);
        }
        // Sin saldos. Si no había monedas, el exchange no puede vender nada que no sea de la prueba.
        if (monedasAntes.compareTo(unidadMinima()) < 0) {
            return pendiente;
        }
        if (idStop != null && stopCerrado == null) {
            return BigDecimal.ZERO;
        }
        // Con monedas previas se descuenta la comisión, por si salió de las compradas: mejor que sobre un resto.
        return pendiente.multiply(BigDecimal.ONE.subtract(comision()));
    }

    private void decidirPorElSaldo(BigDecimal cantidad) {
        BigDecimal libres = esperarSaldo(base, saldo -> saldo.subtract(monedasAntes).compareTo(restos()) < 0);
        if (libres != null && libres.subtract(monedasAntes).compareTo(restos()) < 0) {
            salida.accept("La venta no aparece, pero el saldo dice que se hizo");
            vendidas = vendidas.add(cantidad);
        }
    }

    private BigDecimal pendiente() {
        BigDecimal porElStop = stopCerrado == null ? BigDecimal.ZERO : stopCerrado.unidades();
        return recibidas.subtract(porElStop).subtract(vendidas).max(BigDecimal.ZERO);
    }

    private BigDecimal monedasQueQuedan() {
        BigDecimal libres = esperarSaldo(base, saldo -> saldo.subtract(monedasAntes).compareTo(restos()) < 0);
        BigDecimal sobran = libres == null ? BigDecimal.ZERO : libres.subtract(monedasAntes).max(BigDecimal.ZERO);
        if (libres == null) {
            comprobar("se puede leer el saldo al acabar", false, "el saldo de " + base, "sin respuesta");
        }
        // De la prueba no puede sobrar más de lo comprado. Sin compra confirmada, lo que aparezca es suyo.
        if (recibidas.signum() > 0 && sobran.compareTo(recibidas.add(restos())) > 0) {
            avisarDeMonedasAjenas(sobran.subtract(pendiente()));
            return pendiente();
        }
        boolean vendidoCasiTodo = pendiente().compareTo(recibidas.multiply(BigDecimal.ONE.subtract(CASI_TODO))) <= 0;
        boolean stopSinCerrar = idStop != null && stopCerrado == null;
        // El saldo solo vale si se ha vendido casi todo: si no, puede estar retenido o sin actualizar.
        return libres != null && vendidoCasiTodo && !stopSinCerrar ? sobran : sobran.max(pendiente());
    }

    private void avisarDeMonedasAjenas(BigDecimal cantidad) {
        todoBien = false;
        String linea = "  REVISAR  el saldo de " + base + " ha subido " + unidades(cantidad) + " " + base
                + " por algo ajeno a la prueba: no vendas esas monedas por la prueba";
        salida.accept(linea);
        log.warn("Prueba del exchange: {}", linea.strip());
    }

    // ---------------------------------------------------------------- resumen

    private void resumen(BigDecimal quedan, boolean sinMonedas) {
        if (idCompra == null) {
            salida.accept("No se ha comprado nada.");
            return;
        }
        if (recibidas.signum() == 0 && sinMonedas) {
            salida.accept("No consta ninguna compra. Si apareciera más tarde en la web de " + exchange.nombre()
                    + ", vende esos " + base + " a mano.");
        }
        comprobarVentaEnEuros();
        if (!sinMonedas) {
            salida.accept("QUEDAN " + unidades(quedan) + " " + base + " de la prueba sin vender: véndelas en la web de "
                    + exchange.nombre() + ".");
        }
        BigDecimal eurosDespues = esperarSaldo(EURO, saldo -> true);
        if (eurosDespues == null) {
            salida.accept("No se ha podido leer el saldo para saber cuánto ha costado.");
        } else {
            salida.accept("La prueba ha costado " + euros(eurosAntes.subtract(eurosDespues)) + " EUR"
                    + (sinMonedas ? "." : " (contando las monedas que quedan)."));
        }
        if (todoBien && sinMonedas) {
            salida.accept("Todo ha ido bien y no quedan monedas de la prueba.");
        } else {
            salida.accept("Revisa lo marcado. Órdenes enviadas:");
            enviadas.forEach(orden -> salida.accept("  " + orden));
        }
    }

    /** Los euros tienen que haber cambiado como dicen las órdenes, con las cuentas del modo real. */
    private void comprobarVentaEnEuros() {
        if (ventas.isEmpty() || eurosTrasCompra == null) {
            return;
        }
        BigDecimal cobrado = BigDecimal.ZERO;
        for (Orden venta : ventas) {
            cobrado = cobrado.add(venta.euros()).subtract(RealTradingService.comisionEnEuros(base, venta));
        }
        comprobarSaldo("los euros de la venta son los que calcula la app", EURO, eurosTrasCompra.add(cobrado),
                MARGEN_EUROS);
    }

    // ---------------------------------------------------------------- hablar con el exchange

    /** El id se enseña y queda en el log antes de enviar: es lo que permite rescatar la orden a mano. */
    private Orden enviar(String tipo, UUID id, Supplier<Orden> envio) {
        enviadas.add(tipo + " " + id);
        salida.accept("  orden de " + tipo + ": " + id);
        log.info("Prueba del exchange: se envía la orden de {} {} de {} en {}", tipo, id, base, exchange.nombre());
        return llamar(envio);
    }

    /**
     * El cliente HTTP no envía nada con el hilo interrumpido, y la venta hay que intentarla: la marca se guarda
     * y se devuelve al acabar.
     */
    private <T> T llamar(Supplier<T> llamada) {
        interrumpida |= Thread.interrupted();
        return llamada.get();
    }

    private void cancelar(UUID id) {
        try {
            llamar(() -> {
                exchange.cancelar(base, id);
                return id;
            });
        } catch (RuntimeException e) {
            log.warn("Prueba del exchange: no se pudo cancelar la orden {}", id, e);
        }
    }

    /** @return lo último que se leyó, cumpla o no; nulo si la orden no aparece o no se puede consultar */
    private Orden esperarOrden(UUID id, Predicate<Orden> vale) {
        return consultar(() -> exchange.buscar(base, id).orElse(null), vale);
    }

    /** @return el último saldo libre leído, cumpla o no; nulo si no se puede consultar */
    private BigDecimal esperarSaldo(String moneda, Predicate<BigDecimal> vale) {
        return consultar(() -> exchange.saldos().getOrDefault(moneda, BigDecimal.ZERO), vale);
    }

    private <T> T consultar(Supplier<T> consulta, Predicate<T> vale) {
        T ultimo = null;
        for (int i = 0; i < CONSULTAS; i++) {
            try {
                T leido = llamar(consulta);
                if (leido != null) {
                    ultimo = leido;
                    if (vale.test(leido)) {
                        break;
                    }
                }
            } catch (RuntimeException e) {
                log.warn("Prueba del exchange: consulta fallida", e);
            }
            pausa();
        }
        return ultimo;
    }

    private void pausa() {
        try {
            Thread.sleep(esperaMs);
        } catch (InterruptedException e) {
            interrumpida = true;
        }
    }

    // ---------------------------------------------------------------- comprobaciones y formato

    /** @return el saldo leído; nulo si no se puede consultar */
    private BigDecimal comprobarSaldo(String que, String moneda, BigDecimal esperado, BigDecimal margen) {
        Predicate<BigDecimal> cuadra = saldo -> saldo.subtract(esperado).abs().compareTo(margen) <= 0;
        BigDecimal leido = esperarSaldo(moneda, cuadra);
        comprobar(que, leido != null && cuadra.test(leido), unidades(esperado) + " " + moneda,
                leido == null ? "sin saldo" : unidades(leido) + " " + moneda);
        return leido;
    }

    private void comprobar(String que, boolean bien, Object esperado, Object real) {
        String linea = bien ? "  bien     " + que
                : "  REVISAR  " + que + ": se esperaba " + esperado + " y salió " + real;
        todoBien &= bien;
        salida.accept(linea);
        log.info("Prueba del exchange: {}", linea.strip());
    }

    private void fallo(String que, RuntimeException e) {
        todoBien = false;
        salida.accept("  REVISAR  " + que + ": " + e.getMessage());
        log.error("Prueba del exchange: {}", que, e);
    }

    /** El exchange dijo que no: seguro que no hizo nada. Cualquier otro fallo deja la orden en duda. */
    private static boolean rechazo(RuntimeException e) {
        return e instanceof ExchangeException fallo && !fallo.isIncierta();
    }

    private static boolean cerrada(Orden orden) {
        return orden != null && orden.estado() != Estado.ABIERTA;
    }

    private static String estado(Orden orden) {
        return orden == null ? "no aparece" : orden.estado() + " con " + unidades(orden.unidades());
    }

    private BigDecimal comision() {
        return ExchangeSimulado.de(exchange.nombre()).comision();
    }

    private BigDecimal unidadMinima() {
        return BigDecimal.ONE.movePointLeft(reglas.decimales());
    }

    /** Lo que puede sobrar por redondeo sin que cuente como monedas sin vender. */
    private BigDecimal restos() {
        return unidadMinima().add(recibidas.multiply(MARGEN_UNIDADES));
    }

    private static String euros(BigDecimal importe) {
        BigDecimal corto = importe.setScale(4, RoundingMode.HALF_UP).stripTrailingZeros();
        return corto.setScale(Math.max(2, corto.scale())).toPlainString();
    }

    private static String unidades(BigDecimal cantidad) {
        return cantidad.stripTrailingZeros().toPlainString();
    }
}
