-- GS-YC-006 - Coexistencia con WhatsApp Business.
-- Agrega "conversations.bot_released_at": la última vez que una persona devolvió la conversación al
-- bot. Hace falta para que un eco atrasado no la vuelva a pasar a HUMAN, y para que el bot no responda
-- mensajes anteriores a esa reactivación.
-- Columna opcional: no cambia filas existentes y la versión anterior del backend la ignora. Idempotente.
--
-- Orden de despliegue: (1) aplicar este script, (2) desplegar la aplicación.

BEGIN;

SET LOCAL lock_timeout = '5s';

ALTER TABLE conversations
    ADD COLUMN IF NOT EXISTS bot_released_at TIMESTAMP(6) WITH TIME ZONE;

COMMIT;
