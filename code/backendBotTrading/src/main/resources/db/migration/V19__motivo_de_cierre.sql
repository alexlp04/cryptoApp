-- Por qué se cerró cada posición (señal, stop, objetivo, terminada o anulada). Las anteriores se quedan sin motivo.
ALTER TABLE posicion ADD COLUMN motivo_cierre VARCHAR(20) NULL;
