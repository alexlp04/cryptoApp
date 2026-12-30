-- Símbolos de hasta 20 caracteres (1000SATSUSDT tiene 12) y volúmenes de billones de unidades (issue #185).
--
-- Una sentencia por columna: H2 (usado en SchemaMigrationValidationTest) no admite varios MODIFY. Cada una se
-- puede repetir sin daño si la migración se queda a medias.

ALTER TABLE vela MODIFY symbol VARCHAR(20) NOT NULL;
ALTER TABLE vela MODIFY volume DECIMAL(28, 8);
ALTER TABLE vela MODIFY quote_volume DECIMAL(28, 8);
ALTER TABLE vela MODIFY taker_base_volume DECIMAL(28, 8);
ALTER TABLE vela MODIFY taker_quote_volume DECIMAL(28, 8);
ALTER TABLE cobertura_velas MODIFY symbol VARCHAR(20) NOT NULL;
