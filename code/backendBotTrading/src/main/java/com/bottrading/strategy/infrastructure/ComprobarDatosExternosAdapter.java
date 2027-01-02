package com.bottrading.strategy.infrastructure;

import java.util.List;

import org.springframework.stereotype.Component;

import com.bottrading.strategy.application.port.out.ComprobarDatosExternosPort;

@Component
public class ComprobarDatosExternosAdapter implements ComprobarDatosExternosPort {

    @Override
    public void comprobar(String estrategia, List<String> simbolos) {
        StrategyInspector.comprobarDatosExternos(estrategia, simbolos);
    }
}
