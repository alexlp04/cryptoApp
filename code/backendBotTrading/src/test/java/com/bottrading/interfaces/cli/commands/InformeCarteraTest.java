package com.bottrading.interfaces.cli.commands;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class InformeCarteraTest {

    @Test
    @DisplayName("Dice qué monedas tenían velas sin datos externos, y calla las demás (#192)")
    void velas_sin_datos_externos() {
        List<String> salida = new ArrayList<>();

        InformeCartera.imprimir("""
                {"cartera": {"simbolos": ["BTCUSDT", "SOLUSDT"], "fecha_inicio": "2024-01-01", "fecha_fin": "2024-02-01",
                  "comision": 0.001, "anual_pct": null, "operaciones": 0, "rechazadas_riesgo": 0,
                  "rechazadas_capital": 0, "mantener": {}, "anios": []},
                 "stats": [{"symbol": "BTCUSDT", "op_totales": 0, "velas_sin_externos": 0},
                           {"symbol": "SOLUSDT", "op_totales": 0, "velas_sin_externos": 1200}]}
                """, salida::add);

        assertEquals(List.of("SOLUSDT: 1 200 velas sin datos externos, sin compras posibles"),
                salida.stream().filter(l -> l.contains("sin datos externos")).toList());
    }
}
