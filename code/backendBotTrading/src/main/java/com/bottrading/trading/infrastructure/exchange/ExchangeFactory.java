package com.bottrading.trading.infrastructure.exchange;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFileAttributeView;
import java.util.Properties;
import java.util.Set;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.bottrading.shared.exceptions.EnvironmentConfigException;
import com.bottrading.trading.application.port.out.ExchangePort;

/**
 * Elige el exchange por el fichero de claves ({@code exchange}, {@code key} y {@code secret}): cambiar de uno a
 * otro es cambiar ese fichero. Se lee en cada conexión y las claves no salen nunca en un mensaje.
 */
@Component
public class ExchangeFactory implements ExchangePort.Conexion {

    private final Path fichero;

    public ExchangeFactory(@Value("${cryptoapp.exchange.file}") Path fichero) {
        this.fichero = fichero;
    }

    @Override
    public ExchangePort conectar() {
        Properties p = new Properties();
        try {
            exigirPrivado();
            try (Reader lector = Files.newBufferedReader(fichero)) {
                p.load(lector);
            }
        } catch (IOException e) {
            throw new EnvironmentConfigException("No se puede leer el fichero de claves del exchange: " + fichero, e);
        }
        String clave = p.getProperty("key", "").trim();
        String secreto = p.getProperty("secret", "").trim();
        if (clave.isEmpty() || secreto.isEmpty()) {
            throw new EnvironmentConfigException("Falta key o secret en " + fichero);
        }
        String exchange = p.getProperty("exchange", "").trim().toLowerCase();
        return switch (exchange) {
            case "bitvavo" -> new BitvavoExchange(BitvavoExchange.URL, clave, secreto);
            case "bit2me" -> new Bit2MeExchange(Bit2MeExchange.URL, clave, secreto);
            default -> throw new EnvironmentConfigException(
                    "exchange debe ser bitvavo o bit2me en " + fichero + ", no '" + exchange + "'");
        };
    }

    private void exigirPrivado() throws IOException {
        PosixFileAttributeView vista = Files.getFileAttributeView(fichero, PosixFileAttributeView.class);
        if (vista == null) {
            return; // Windows
        }
        Set<PosixFilePermission> permisos = vista.readAttributes().permissions();
        if (permisos.stream().anyMatch(permiso -> !permiso.name().startsWith("OWNER_"))) {
            throw new EnvironmentConfigException("Otros usuarios pueden leer las claves: chmod 600 " + fichero);
        }
    }
}
