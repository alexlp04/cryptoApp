package com.bottrading.config;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Ajustes de application.properties de los que depende que los datos sean correctos. */
class ApplicationPropertiesTest {

    @Test
    @DisplayName("Cada petición de la API no comparte una sesión de Hibernate (#181)")
    void openInViewIsDisabled() throws IOException {
        Properties props = new Properties();
        try (InputStream in = getClass().getResourceAsStream("/application.properties")) {
            props.load(in);
        }

        assertEquals("false", props.getProperty("spring.jpa.open-in-view"));
    }
}
