package com.bottrading.interfaces.cli.commands;

import java.math.BigDecimal;
import java.util.List;
import java.util.function.Supplier;

import com.bottrading.interfaces.cli.CliCommandContext;
import com.bottrading.interfaces.cli.CliInputValidator;
import com.bottrading.trading.application.port.out.ExchangePort;

/** Comprueba las claves del exchange: saldo y mínimos. Solo lee, nunca opera. */
public final class ExchangeCommand implements CliCommand {

    private final Supplier<ExchangePort> conexion;

    public ExchangeCommand(Supplier<ExchangePort> conexion) {
        this.conexion = conexion;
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
        ExchangePort exchange = conexion.get();
        BigDecimal euros = exchange.saldos().getOrDefault("EUR", BigDecimal.ZERO);
        context.println().accept(exchange.nombre() + ": claves correctas, " + euros.toPlainString() + " EUR libres");
        for (String base : List.of("BTC", "ETH", "SOL")) {
            ExchangePort.Reglas r = exchange.reglas(base);
            context.println().accept("  " + base + "/EUR: orden mínima " + r.minEuros().toPlainString() + " EUR y "
                    + r.minUnidades().toPlainString() + " " + base);
        }
    }
}
