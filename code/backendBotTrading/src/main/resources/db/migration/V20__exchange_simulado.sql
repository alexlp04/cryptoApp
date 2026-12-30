-- Cada estrategia paga en la simulación la comisión de su exchange. El valor por defecto permite que la versión
-- anterior de la aplicación siga insertando sobre este esquema.
ALTER TABLE instancia_estrategia ADD COLUMN exchange_simulado VARCHAR(20) NOT NULL DEFAULT 'BIT2ME';

-- Las terminadas operaron con la tarifa de Binance (0,10 %).
UPDATE instancia_estrategia SET exchange_simulado = 'BINANCE' WHERE estado = 'TERMINADA';
