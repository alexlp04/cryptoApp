package com.bottrading.interfaces.cli.commands;

import java.math.BigDecimal;
import java.util.Optional;

import com.bottrading.interfaces.cli.CliCommandContext;
import com.bottrading.interfaces.cli.CliInputValidator;
import com.bottrading.shared.domain.ExchangeSimulado;
import com.bottrading.shared.utils.CommandParser;
import com.bottrading.shared.utils.PathConfig;

/**
 * Handles trade command orchestration from CLI.
 */
public final class TradeCommand implements CliCommand {

    private record WalletSelection(Long walletId, BigDecimal disponible) {
    }

    @Override
    public String name() {
        return "trade";
    }

    @Override
    public void execute(String[] parts, CliCommandContext context) {
        if (!CliInputValidator.requireLogin(context)) {
            return;
        }

        CommandParser args = new CommandParser(parts);

        if (!CliInputValidator.validateParser(args, context)) {
            return;
        }

        if (!validarArgumentos(args, context)) {
            return;
        }

        if (args.isReal()) {
            // La ejecución real existe (RealTradingService), pero no se ofrece hasta probarla con una orden mínima.
            context.println().accept("El modo real (-r) todavía no está disponible. "
                    + "Usa -v para operar en paper trading.");
            return;
        }

        if (!validarEstrategiaYModelo(args, context)) {
            return;
        }

        // Antes de preguntar nada: un nombre mal escrito no debe aparecer al final.
        ExchangeSimulado exchange = ExchangeSimulado.de(args.getExchange());

        WalletSelection walletSelection = seleccionarWallet(context);
        BigDecimal capitalAsignado = leerCapitalAsignado(context, walletSelection.disponible());
        if (capitalAsignado == null) {
            return;
        }

        BigDecimal risk = CliInputValidator.readRiskPerTrade(context, "Riesgo por trade, fracción del capital que se pierde si salta el stop (0.01 = 1 %, máx. 0.10): ");
        if (risk == null) {
            return;
        }

        context.strategyLifecycleUseCase().iniciarTradeRT(args.getEstrategia(), args.getModelo(), args.getTimeframe(),
                args.getCoins(), args.isReal(), walletSelection.walletId(), risk, capitalAsignado,
                context.sessionManager().getCurrentUser().getId(), exchange);
        context.println().accept("Bot lanzado en segundo plano con exito.");
        context.println().accept("Se simula con la comisión de " + exchange.nombre() + ": "
                + exchange.comision().movePointRight(2).stripTrailingZeros().toPlainString() + " % por compra o venta.");
    }

    private boolean validarArgumentos(CommandParser args, CliCommandContext context) {

        if ((!args.isReal() && !args.isVirtual()) || (args.isReal() && args.isVirtual())
                || args.getTimeframe() == null || args.getCoins().isEmpty()
                || (args.getEstrategia() == null && args.getModelo() == null)) {
            context.println().accept(
                    "Uso correcto: trade -v|-r [-strategy <nombre>] [-model <nombre>] -tf <timeframe> -coins <coin1> [coin2...]"
                            + " [-exchange bit2me|bitvavo|binance]");
            return false;
        }

        return CliInputValidator.timeframeSoportado(args.getTimeframe(), context);
    }

    private boolean validarEstrategiaYModelo(CommandParser args, CliCommandContext context) {

        if (args.getModelo() != null && args.getEstrategia() == null) {
            context.println().accept("Error: -model requiere tambien -strategy para calcular indicadores.");
            context.println().accept("Uso: trade -v -model <nombre> -strategy <estrategia> -tf <tf> -coins <coin1> [coin2...]");
            return false;
        }

        if (args.getEstrategia() != null && !PathConfig.existeEstrategia(args.getEstrategia())) {
            context.println().accept("Error: No se encuentra el script de estrategia '" + args.getEstrategia() + ".py'.");
            return false;
        }

        if (args.getModelo() != null) {
            for (String coin : args.getCoins()) {
                Optional<String> motivo = PathConfig.motivoParaNoUsarModelo(
                        args.getModelo(), args.getEstrategia(), args.getTimeframe(), coin);
                if (motivo.isPresent()) {
                    context.println().accept("Error: " + motivo.get());
                    // La pista solo sirve si no existe: a un modelo de otra moneda no lo arregla el mensaje genérico.
                    if (!PathConfig.existeModelo(args.getModelo(), args.getTimeframe(), coin)) {
                        context.println().accept("Pista: Ejecuta primero -> train -model " + args.getModelo()
                                + " -strategy " + args.getEstrategia()
                                + " -tf " + args.getTimeframe() + " -coins " + coin);
                    }
                    return false;
                }
            }
        }

        return true;
    }

    private WalletSelection seleccionarWallet(CliCommandContext context) {

        context.println().accept("\nSelecciona una wallet:");
        context.walletManagementUseCase().listarWallets().forEach(context.println());

        context.print().accept("Nombre exacto de la wallet: ");
        String walletName = context.scanner().nextLine().trim();

        BigDecimal balanceTotal = context.walletManagementUseCase().getBalance(walletName);
        Long walletId = context.walletManagementUseCase().obtenerIdPorNombre(walletName);
        BigDecimal comprometido = context.strategyCatalogUseCase().getCapitalComprometido(walletId);
        BigDecimal disponible = balanceTotal.subtract(comprometido);

        context.println().accept(String.format("Saldo Total: %s | En Silos: %s | DISPONIBLE: %s",
                balanceTotal, comprometido, disponible));

        return new WalletSelection(walletId, disponible);
    }

    private BigDecimal leerCapitalAsignado(CliCommandContext context, BigDecimal disponible) {

        BigDecimal capitalAsignado = CliInputValidator.readPositiveBigDecimal(context,
            "Capital a asignar a este bot: ", "capital asignado");
        if (capitalAsignado == null) {
            return null;
        }

        if (capitalAsignado.compareTo(disponible) > 0) {
            throw new IllegalArgumentException("Saldo insuficiente en la wallet.");
        }

        return capitalAsignado;
    }
}
