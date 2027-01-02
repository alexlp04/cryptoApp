package com.bottrading.shared.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class PathConfigTest {

    @Test
    @DisplayName("Una raíz explícita manda sobre la búsqueda desde user.dir (imagen Docker sin la estructura del repo)")
    void explicit_root_wins(@TempDir Path tmp) {
        assertEquals(tmp.toAbsolutePath().toString(), PathConfig.calculateProjectRoot(tmp.toString(), "/otro/sitio"));
    }

    @Test
    @DisplayName("Sin raíz explícita sube desde user.dir hasta la carpeta que contiene code/backendBotTrading")
    void finds_root_walking_up(@TempDir Path tmp) throws Exception {
        Files.createDirectories(tmp.resolve("code/backendBotTrading/src"));

        String root = PathConfig.calculateProjectRoot(null, tmp.resolve("code/backendBotTrading/src").toString());

        assertEquals(tmp.toAbsolutePath().toString(), root);
    }

    @Test
    @DisplayName("Sin estructura ni raíz explícita cae a user.dir")
    void falls_back_to_user_dir(@TempDir Path tmp) {
        assertEquals(tmp.toString(), PathConfig.calculateProjectRoot("  ", tmp.toString()));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"../x", "a/b", "a\\b", "..", "/etc/passwd"})
    @DisplayName("Los nombres que escapan del directorio se rechazan (también null)")
    void traversal_names_are_rejected(String nombre) {
        assertThrows(IllegalArgumentException.class, () -> PathConfig.getValidStrategyPath(nombre));
        assertFalse(PathConfig.existeEstrategia(nombre));
        assertFalse(PathConfig.existeModelo(nombre, "1h", "BTCUSDT"));
        assertFalse(PathConfig.existeModelo("rf", nombre, "BTCUSDT"));
        assertFalse(PathConfig.existeModelo("rf", "1h", nombre));
    }

    private static final String AJENO = "El modelo 'mio' se entrenó para %s en %s con %s.";

    private static void modelo(Path carpeta, String nombre, String symbol, String timeframe, String estrategia)
            throws Exception {
        Files.createFile(carpeta.resolve(nombre + ".pkl"));
        Files.writeString(carpeta.resolve(nombre + ".metadata.json"),
                "{\"provenance\":{\"symbol\":\"%s\",\"timeframe\":\"%s\",\"strategy_name\":\"%s\"}}"
                        .formatted(symbol, timeframe, estrategia));
    }

    private static Optional<String> motivo(Path carpeta, String modelo) {
        return PathConfig.motivoParaNoUsarModelo(carpeta, modelo, "Ruptura", "1h", "BTCUSDT");
    }

    @ParameterizedTest
    @CsvSource({"ETHUSDT, 1h, Ruptura", "BTCUSDT, 12h, Ruptura", "BTCUSDT, 1h, Otra"})
    @DisplayName("Un modelo renombrado de otra moneda, temporalidad o estrategia se rechaza diciendo de cuál es")
    void foreign_model_is_rejected(String symbol, String timeframe, String estrategia, @TempDir Path tmp)
            throws Exception {
        modelo(tmp, "mio", symbol, timeframe, estrategia);

        assertEquals(Optional.of(AJENO.formatted(symbol, timeframe, estrategia)), motivo(tmp, "mio"));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"{}", "esto no es json", "{\"provenance\":{}}"})
    @DisplayName("Sin metadatos, sin el bloque o ilegible se acepta: Python lo comprueba al cargar")
    void model_without_metadata_is_accepted(String metadatos, @TempDir Path tmp) throws Exception {
        Files.createFile(tmp.resolve("mio.pkl"));
        if (metadatos != null) {
            Files.writeString(tmp.resolve("mio.metadata.json"), metadatos);
        }

        assertEquals(Optional.empty(), motivo(tmp, "mio"));
    }

    @Test
    @DisplayName("El de la estrategia exacta va antes que el nombre libre, como en Python")
    void exact_strategy_model_comes_first(@TempDir Path tmp) throws Exception {
        modelo(tmp, "rf", "ETHUSDT", "1h", "Ruptura");
        modelo(tmp, "rf_1h_BTCUSDT_Ruptura", "BTCUSDT", "1h", "Ruptura");

        assertEquals(Optional.empty(), motivo(tmp, "rf"));
        assertEquals(Optional.empty(),
                PathConfig.motivoParaNoUsarModelo(tmp, "rf", "Ruptura.py", "1h", "BTCUSDT"));
    }

    @Test
    @DisplayName("Una variante entrenada con otra estrategia se encuentra y se rechaza")
    void variant_of_another_strategy_is_rejected(@TempDir Path tmp) throws Exception {
        modelo(tmp, "mio_1h_BTCUSDT_Otra", "BTCUSDT", "1h", "Otra");

        assertEquals(Optional.of(AJENO.formatted("BTCUSDT", "1h", "Otra")), motivo(tmp, "mio"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"mio", "../mio"})
    @DisplayName("Un modelo que no está, o con un nombre que escapa de la carpeta, no se encuentra")
    void missing_model(String nombre, @TempDir Path tmp) {
        assertEquals(Optional.of("No se encuentra el modelo '" + nombre + "' para BTCUSDT en 1h."),
                motivo(tmp, nombre));
    }
}
