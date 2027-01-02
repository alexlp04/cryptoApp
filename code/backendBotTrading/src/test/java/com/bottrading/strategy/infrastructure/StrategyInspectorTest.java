package com.bottrading.strategy.infrastructure;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import com.bottrading.shared.exceptions.StrategyExecutionException;
import com.bottrading.shared.exceptions.ValidationException;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class StrategyInspectorTest {

    @Test
    @DisplayName("Nombres con traversal o inexistentes se rechazan antes de lanzar Python (#117)")
    void invalid_names_are_rejected_before_running_anything() {
        assertThrows(IllegalArgumentException.class, () -> StrategyInspector.getWarmupPeriod("../x"));
        assertThrows(IllegalArgumentException.class, () -> StrategyInspector.getWarmupPeriod("..\\x"));
        assertThrows(IllegalArgumentException.class, () -> StrategyInspector.getWarmupPeriod("NoExiste"));
    }

    @Test
    @DisplayName("Un nombre con salto de línea e import malicioso no se ejecuta como código")
    void newline_injection_is_rejected() {
        assertThrows(IllegalArgumentException.class,
                () -> StrategyInspector.getWarmupPeriod("a'\nimport os\nos.system('x')\n'"));
    }

    @Test
    @DisplayName("Nombre vacío o nulo se rechaza")
    void blank_name_is_rejected() {
        assertThrows(IllegalArgumentException.class, () -> StrategyInspector.getWarmupPeriod(" "));
        assertThrows(IllegalArgumentException.class, () -> StrategyInspector.getWarmupPeriod(null));
    }

    @Test
    @DisplayName("Solo el fallo de la estrategia es un dato inválido; el de Python no la culpa (#192)")
    void comprobacion_de_datos_externos() {
        assertDoesNotThrow(() -> StrategyInspector.revisarComprobacion("S", 0, "aviso"));
        ValidationException mala = assertThrows(ValidationException.class,
                () -> StrategyInspector.revisarComprobacion("S", 3, "un aviso\nNo hay datos externos para RAROUSDT\n"));
        assertEquals("No se puede lanzar la estrategia 'S': No hay datos externos para RAROUSDT", mala.getMessage());
        assertThrows(StrategyExecutionException.class,
                () -> StrategyInspector.revisarComprobacion("S", 1, "ModuleNotFoundError: pandas"));
    }
}
