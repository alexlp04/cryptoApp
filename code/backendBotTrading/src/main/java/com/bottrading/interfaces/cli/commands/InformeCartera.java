package com.bottrading.interfaces.cli.commands;

import java.util.Locale;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/** Resultado de un backtest de cartera en tablas cortas: cartera, año a año y lo que aporta cada moneda. */
final class InformeCartera {

    private static final String FILA_RESUMEN = "%-38s %12s %20s";
    private static final String FILA_ANIO = "%-5s %11s %12s %12s %11s %18s";
    private static final String FILA_MONEDA = "%-12s %11s %22s";

    private InformeCartera() {
    }

    static void imprimir(String resultado, Consumer<String> salida) {
        if (resultado == null) {
            return;
        }
        JsonObject json = JsonParser.parseString(resultado).getAsJsonObject();
        if (!json.has("cartera")) {
            return;
        }
        JsonObject cartera = json.getAsJsonObject("cartera");
        resumen(cartera, salida);
        anios(cartera, salida);
        monedas(json, salida);
        sinDatosExternos(json, salida);
    }

    /** Para no confundir «no compró» con «no podía comprar». */
    private static void sinDatosExternos(JsonObject json, Consumer<String> salida) {
        for (JsonElement elemento : json.getAsJsonArray("stats")) {
            JsonObject moneda = elemento.getAsJsonObject();
            long velas = moneda.has("velas_sin_externos") ? moneda.get("velas_sin_externos").getAsLong() : 0;
            if (velas > 0) {
                salida.accept(moneda.get("symbol").getAsString() + ": "
                        + String.format(Locale.ROOT, "%,d", velas).replace(',', ' ')
                        + " velas sin datos externos, sin compras posibles");
            }
        }
    }

    private static void resumen(JsonObject cartera, Consumer<String> salida) {
        JsonObject mantener = cartera.getAsJsonObject("mantener");
        String simbolos = cartera.getAsJsonArray("simbolos").asList().stream().map(JsonElement::getAsString)
                .collect(Collectors.joining(", "));
        salida.accept("");
        salida.accept("Cartera: " + simbolos);
        salida.accept("Del " + fecha(cartera, "fecha_inicio") + " a " + fecha(cartera, "fecha_fin") + ", comisión del "
                + dosDecimales(cartera.get("comision").getAsDouble() * 100) + " % por compra o venta");
        salida.accept("Capital inicial: " + numero(cartera, "capital_inicial") + ", capital final: "
                + numero(cartera, "capital_final"));
        salida.accept("");
        salida.accept(fila(FILA_RESUMEN, "", "Cartera", "Comprar y mantener"));
        salida.accept(fila(FILA_RESUMEN, "Ganancia total", porcentaje(cartera, "ganancia_pct"),
                porcentaje(mantener, "ganancia_pct")));
        salida.accept(fila(FILA_RESUMEN, "Ganancia anual", porcentaje(cartera, "anual_pct"),
                porcentaje(mantener, "anual_pct")));
        salida.accept(fila(FILA_RESUMEN, "Sharpe (ganancia frente a vaivenes)", numero(cartera, "sharpe"),
                numero(mantener, "sharpe")));
        salida.accept(fila(FILA_RESUMEN, "Peor caída", porcentaje(cartera, "peor_caida_pct"),
                porcentaje(mantener, "peor_caida_pct")));
        if (cartera.get("anual_pct").isJsonNull()) {
            salida.accept("(-: con menos de un año de datos no hay ganancia anual)");
        }
        salida.accept("");
        salida.accept("Operaciones: " + cartera.get("operaciones").getAsLong() + ". Comisiones pagadas: "
                + numero(cartera, "comisiones"));
        salida.accept("Compras rechazadas: " + cartera.get("rechazadas_riesgo").getAsLong() + " por riesgo, "
                + cartera.get("rechazadas_capital").getAsLong() + " por falta de dinero");
    }

    private static void anios(JsonObject cartera, Consumer<String> salida) {
        salida.accept("");
        salida.accept(fila(FILA_ANIO, "Año", "Ganancia", "Peor caída", "Operaciones", "Mantener", "Caída al mantener"));
        for (JsonElement elemento : cartera.getAsJsonArray("anios")) {
            JsonObject anio = elemento.getAsJsonObject();
            salida.accept(fila(FILA_ANIO, anio.get("anio").getAsInt(), porcentaje(anio, "ganancia_pct"),
                    porcentaje(anio, "peor_caida_pct"), anio.get("operaciones").getAsLong(),
                    porcentaje(anio, "mantener_pct"), porcentaje(anio, "mantener_caida_pct")));
        }
    }

    /** Con el capital compartido, el resultado de cada moneda es lo que aporta a la cartera. */
    private static void monedas(JsonObject json, Consumer<String> salida) {
        salida.accept("");
        salida.accept(fila(FILA_MONEDA, "Moneda", "Operaciones", "Aportado a la cartera"));
        for (JsonElement elemento : json.getAsJsonArray("stats")) {
            JsonObject moneda = elemento.getAsJsonObject();
            salida.accept(fila(FILA_MONEDA, moneda.get("symbol").getAsString(), moneda.get("op_totales").getAsLong(),
                    numero(moneda, "retorno_total")));
        }
        salida.accept("");
    }

    private static String fila(String formato, Object... columnas) {
        return String.format(formato, columnas);
    }

    private static String fecha(JsonObject objeto, String clave) {
        String iso = objeto.get(clave).getAsString();
        return iso.substring(0, Math.min(10, iso.length()));
    }

    /** "-" si el motor no da el dato. */
    private static String numero(JsonObject objeto, String clave) {
        JsonElement valor = objeto.get(clave);
        return valor == null || valor.isJsonNull() ? "-" : dosDecimales(valor.getAsDouble());
    }

    private static String porcentaje(JsonObject objeto, String clave) {
        String valor = numero(objeto, clave);
        return "-".equals(valor) ? valor : valor + " %";
    }

    private static String dosDecimales(double valor) {
        return String.format(Locale.ROOT, "%.2f", valor);
    }
}
