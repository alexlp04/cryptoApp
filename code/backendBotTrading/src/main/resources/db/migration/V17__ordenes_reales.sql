-- Operar en un exchange: cada orden se apunta (su id lo ponemos nosotros) antes de enviarla, para poder averiguar qué fue
-- de ella si se pierde la respuesta o se cae la aplicación. En las posiciones simuladas todo queda a NULL.
ALTER TABLE posicion ADD COLUMN exchange VARCHAR(20) NULL;
ALTER TABLE posicion ADD COLUMN orden_entrada VARCHAR(36) NULL;
ALTER TABLE posicion ADD COLUMN orden_stop VARCHAR(36) NULL;
ALTER TABLE posicion ADD COLUMN orden_salida VARCHAR(36) NULL;
ALTER TABLE posicion ADD COLUMN unidades_vendidas DECIMAL(24, 8) NULL;
ALTER TABLE posicion ADD COLUMN flujo_euros DECIMAL(20, 8) NULL;
