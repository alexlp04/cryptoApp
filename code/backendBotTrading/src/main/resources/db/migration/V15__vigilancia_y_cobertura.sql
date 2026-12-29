-- Hasta cuándo se ha vigilado cada moneda de una estrategia (milisegundos UTC).
CREATE TABLE vigilancia (
    instancia_id BIGINT NOT NULL,
    simbolo VARCHAR(20) NOT NULL,
    vigilada_hasta BIGINT NOT NULL,
    PRIMARY KEY (instancia_id, simbolo),
    CONSTRAINT fk_vigilancia_instancia FOREIGN KEY (instancia_id) REFERENCES instancia_estrategia (id)
);

-- Se apuntaron como descargados tramos con velas perdidas: se olvida la cobertura para que se vuelvan a pedir.
-- No borra ninguna vela.
TRUNCATE TABLE cobertura_velas;
