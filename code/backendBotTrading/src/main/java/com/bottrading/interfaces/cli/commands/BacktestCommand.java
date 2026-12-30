package com.bottrading.interfaces.cli.commands;

import java.math.BigDecimal;
import java.util.stream.Collectors;

import com.bottrading.interfaces.cli.CliCommandContext;
import com.bottrading.interfaces.cli.CliInputValidator;
import com.bottrading.shared.utils.CommandParser;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;

/**
 * Handles backtest command.
 */
public final class BacktestCommand implements CliCommand {

    @Override
    public String name() {
        return "backtest";
    }

    @Override
    public void execute(String[] parts, CliCommandContext context) {
        ejecutar(parts, context);
    }

    /** false si el backtest no ha llegado a lanzarse (lo usa 'test' para contarlo como fallo). */
    boolean ejecutar(String[] parts, CliCommandContext context) {
        CommandParser args = new CommandParser(parts);

        if (!CliInputValidator.validateParser(args, context)) {
            return false;
        }

        if (!CliInputValidator.requireStrategyTimeframeAndCoins(args,
                "Uso: backtest -strategy <nombre> [-model <nombre>] -tf <timeframe> -coins <coin1> [coin2...]",
                context)) {
            return false;
        }

        if (!validarModelo(args, context)) {
            return false;
        }

        BigDecimal capitalAsignado = CliInputValidator.readPositiveBigDecimal(context, "Capital a asignar: ", "capital");
        if (capitalAsignado == null) {
            return false;
        }

        BigDecimal risk = CliInputValidator.readRiskPerTrade(context, "Riesgo por trade, fracción del capital que se pierde si salta el stop (0.01 = 1 %, máx. 0.10): ");
        if (risk == null) {
            return false;
        }

        boolean limpiarBacktestsPrevios = CliInputValidator.readYesNo(context,
                "Eliminar archivos de backtest previos? (s/n): ");

        boolean guardarTrades = CliInputValidator.readYesNo(context, "Guardar trades del backtest en CSV? (s/n): ");

        String modoMsg = args.getModelo() != null
                ? "Iniciando Backtest con modelo IA: " + args.getModelo() + "..."
                : "Iniciando Backtest clásico...";
        context.println().accept(modoMsg);

        String resultado = context.executeBacktestUseCase().ejecutarBacktest(
                args.getEstrategia(),
                args.getModelo(),
                args.getTimeframe(),
                args.getCoins(),
                capitalAsignado,
                risk,
                limpiarBacktestsPrevios,
                guardarTrades);
        avisarSinProbar(resultado, context);
        context.println().accept("Backtest finalizado. Resultados guardados en CSV.");
        return true;
    }

    private void avisarSinProbar(String resultado, CliCommandContext context) {
        if (resultado == null) {
            return;
        }
        JsonElement sinProbar = JsonParser.parseString(resultado).getAsJsonObject().get("skipped_symbols");
        if (sinProbar != null && !sinProbar.getAsJsonArray().isEmpty()) {
            context.println().accept("Sin probar por falta de datos o de modelo: " + sinProbar.getAsJsonArray()
                    .asList().stream().map(JsonElement::getAsString).collect(Collectors.joining(", ")));
        }
    }

    private boolean validarModelo(CommandParser args, CliCommandContext context) {
        if (args.getModelo() != null && args.getEstrategia() == null) {
            context.println().accept("Error: -model requiere también -strategy para calcular indicadores.");
            context.println().accept(
                    "Uso: backtest -strategy <nombre> -model <nombre> -tf <timeframe> -coins <coin1> [coin2...]");
            return false;
        }
        return true;
    }
}
