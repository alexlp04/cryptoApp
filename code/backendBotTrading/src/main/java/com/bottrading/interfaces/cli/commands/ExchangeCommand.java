package com.bottrading.interfaces.cli.commands;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import com.bottrading.interfaces.cli.CliCommandContext;
import com.bottrading.interfaces.cli.CliInputValidator;
import com.bottrading.trading.application.PruebaExchange;
import com.bottrading.trading.application.port.out.ExchangePort;

/**
 * {@code exchange} comprueba las claves (saldo y mínimos, solo lee). {@code exchange probar} lanza una orden real
 * mínima, con confirmación.
 */
public final class ExchangeCommand implements CliCommand {

    private static final List<String> MONEDAS = List.of("BTC", "ETH", "SOL");
    private static final String USO_PROBAR = "Uso: exchange probar [BTC|ETH|SOL]";

    private final Supplier<ExchangePort> conexion;
    private final BooleanSupplier hayEstrategiasReales;

    public ExchangeCommand(Supplier<ExchangePort> conexion, BooleanSupplier hayEstrategiasReales) {
        this.conexion = conexion;
        this.hayEstrategiasReales = hayEstrategiasReales;
    }

    @Override
    public String name() {
        return "exchange";
    }

    @Override
    public void execute(String[] parts, CliCommandContext context) {
        if (!CliInputValidator.requireLogin(context)) {
            return;
        }
        if (parts.length > 1 && "probar".equalsIgnoreCase(parts[1])) {
            probar(parts, context);
        } else {
            comprobarClaves(context);
        }
    }

    private void comprobarClaves(CliCommandContext context) {
        ExchangePort exchange = conexion.get();
        BigDecimal euros = exchange.saldos().getOrDefault("EUR", BigDecimal.ZERO);
        context.println().accept(exchange.nombre() + ": claves correctas, " + euros.toPlainString() + " EUR libres");
        for (String base : MONEDAS) {
            ExchangePort.Reglas r = exchange.reglas(base);
            context.println().accept("  " + base + "/EUR: orden mínima " + r.minEuros().toPlainString() + " EUR y "
                    + r.minUnidades().toPlainString() + " " + base);
        }
    }

    private void probar(String[] parts, CliCommandContext context) {
        String base = parts.length > 2 ? parts[2].toUpperCase(Locale.ROOT) : "BTC";
        if (parts.length > 3 || !MONEDAS.contains(base)) {
            context.println().accept("Moneda no válida. " + USO_PROBAR);
            return;
        }
        if (hayEstrategiasReales.getAsBoolean()) {
            context.println().accept("Hay estrategias reales sin terminar y los saldos se mezclarían: termínalas antes.");
            return;
        }
        ExchangePort exchange = conexion.get();
        PruebaExchange prueba = new PruebaExchange(exchange, base, context.println());
        PruebaExchange.Plan plan = prueba.preparar();
        avisar(exchange.nombre(), base, plan, context);
        if (!CliInputValidator.readConfirmation(context, "Escribe COMPRAR para seguir: ", "COMPRAR")) {
            context.println().accept("No se ha enviado ninguna orden.");
            return;
        }
        prueba.ejecutar(plan);
    }

    private static void avisar(String exchange, String base, PruebaExchange.Plan plan, CliCommandContext context) {
        context.println().accept("Prueba con orden real en " + exchange + ": comprar " + base + ", poner el stop, "
                + "cancelarlo y vender.");
        context.println().accept("Importe: " + plan.euros().toPlainString() + " EUR. Coste aproximado: "
                + plan.costeAproximado().setScale(2, RoundingMode.CEILING).toPlainString() + " EUR.");
        context.println().accept("Es dinero de verdad. Si la app se corta a medias, vende las monedas en la web de "
                + exchange + ".");
    }
}
