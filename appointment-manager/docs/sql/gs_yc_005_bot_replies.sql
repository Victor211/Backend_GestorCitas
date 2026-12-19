-- GS-YC-005 - Respuesta automática del bot para YCloud.
-- Agrega a "ycloud_webhook_events" lo necesario para saber hasta dónde llegó cada respuesta y no
-- repetir ni el bot ni el envío después de un fallo o un reinicio:
--   send_time   fecha del mensaje según WhatsApp (para no responder mensajes antiguos)
--   reply_state avance de la respuesta
--   reply_text  respuesta generada y todavía no confirmada (o a revisar)
-- Solo agrega columnas opcionales: las filas y tablas actuales no cambian, y la versión anterior del
-- backend sigue funcionando con ellas. Requiere gs_yc_004. Idempotente.
--
-- Orden de despliegue: (1) aplicar este script, (2) desplegar la aplicación.

BEGIN;

SET LOCAL lock_timeout = '5s';

ALTER TABLE ycloud_webhook_events
    ADD COLUMN IF NOT EXISTS send_time TIMESTAMP(6) WITH TIME ZONE,
    ADD COLUMN IF NOT EXISTS reply_state VARCHAR(20),
    ADD COLUMN IF NOT EXISTS reply_text TEXT;

ALTER TABLE ycloud_webhook_events
    DROP CONSTRAINT IF EXISTS ycloud_webhook_events_reply_state_check;
ALTER TABLE ycloud_webhook_events
    ADD CONSTRAINT ycloud_webhook_events_reply_state_check
        CHECK (reply_state IN ('WAITING', 'GENERATING', 'READY', 'SENDING', 'SENT', 'SKIPPED',
                               'SEND_FAILED', 'UNCERTAIN'));

COMMIT;
