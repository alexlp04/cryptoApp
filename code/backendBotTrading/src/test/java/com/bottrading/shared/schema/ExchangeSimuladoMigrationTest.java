package com.bottrading.shared.schema;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ExchangeSimuladoMigrationTest {

    private static final String URL =
            "jdbc:h2:mem:v20;MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;DB_CLOSE_DELAY=-1";

    @Test
    @DisplayName("V20: las terminadas quedan como binance, las demás y las nuevas como bit2me")
    void terminated_strategies_keep_binance() throws SQLException {
        migrarHasta("19");
        try (var conexion = DriverManager.getConnection(URL, "sa", ""); Statement sql = conexion.createStatement()) {
            insertar(sql, 1, "TERMINADA");
            insertar(sql, 2, "ACTIVA");

            migrarHasta("20");
            insertar(sql, 3, "CREADA"); // como inserta la versión anterior: sin nombrar la columna

            assertEquals("BINANCE", exchange(sql, 1));
            assertEquals("BIT2ME", exchange(sql, 2));
            assertEquals("BIT2ME", exchange(sql, 3));
        }
    }

    private static void migrarHasta(String version) {
        Flyway.configure().dataSource(URL, "sa", "").target(version).load().migrate();
    }

    private static void insertar(Statement sql, int id, String estado) throws SQLException {
        sql.executeUpdate("INSERT INTO instancia_estrategia (id, estado, es_real) VALUES (" + id + ", '" + estado
                + "', FALSE)");
    }

    private static String exchange(Statement sql, int id) throws SQLException {
        try (ResultSet filas = sql.executeQuery(
                "SELECT exchange_simulado FROM instancia_estrategia WHERE id = " + id)) {
            filas.next();
            return filas.getString(1);
        }
    }
}
