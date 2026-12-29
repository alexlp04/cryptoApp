package com.bottrading.shared.utils;

import static org.junit.jupiter.api.Assertions.assertTimeout;

import java.time.Duration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ConsoleLoaderTest {

    @Test
    @DisplayName("Parar la animación no espera a que acabe su fotograma (#168)")
    void stop_does_not_wait_for_the_frame() throws InterruptedException {
        ConsoleLoader loader = ConsoleLoader.getInstance();
        loader.startDots("prueba"); // un fotograma cada 400 ms
        Thread.sleep(50); // ya está en la pausa

        assertTimeout(Duration.ofMillis(200), loader::stopClear);
    }
}
