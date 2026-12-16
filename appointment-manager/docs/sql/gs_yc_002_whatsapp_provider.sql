-- GS-YC-002 - Proveedor de WhatsApp por negocio (META o YCLOUD).
-- Agrega a "businesses":
--   * whatsapp_provider: NOT NULL, por defecto META. Las filas existentes quedan en META.
--   * whatsapp_sender_phone: número emisor en YCloud, en formato E.164 (+595981123456). Opcional,
--     único cuando está informado y obligatorio solo para negocios YCLOUD.
-- No borra columnas ni reescribe datos existentes. Idempotente.
--
-- Orden de despliegue: (1) aplicar este script, (2) desplegar la aplicación. La versión anterior
-- ignora las columnas nuevas.
-- Si otra sesión tiene bloqueada la tabla (por ejemplo, una transacción abierta en DBeaver), el script
-- falla a los 5 segundos sin cambiar nada, en lugar de quedarse esperando y frenar al backend.

BEGIN;

SET LOCAL lock_timeout = '5s';

ALTER TABLE businesses
    ADD COLUMN IF NOT EXISTS whatsapp_provider VARCHAR(10) NOT NULL DEFAULT 'META';

ALTER TABLE businesses
    ADD COLUMN IF NOT EXISTS whatsapp_sender_phone VARCHAR(16);

ALTER TABLE businesses
    DROP CONSTRAINT IF EXISTS businesses_whatsapp_provider_check;

ALTER TABLE businesses
    ADD CONSTRAINT businesses_whatsapp_provider_check
        CHECK (whatsapp_provider IN ('META', 'YCLOUD'));

ALTER TABLE businesses
    DROP CONSTRAINT IF EXISTS businesses_whatsapp_sender_phone_format_check;

ALTER TABLE businesses
    ADD CONSTRAINT businesses_whatsapp_sender_phone_format_check
        CHECK (whatsapp_sender_phone ~ '^\+[1-9][0-9]{6,14}$');

ALTER TABLE businesses
    DROP CONSTRAINT IF EXISTS businesses_ycloud_sender_phone_check;

ALTER TABLE businesses
    ADD CONSTRAINT businesses_ycloud_sender_phone_check
        CHECK (whatsapp_provider <> 'YCLOUD' OR whatsapp_sender_phone IS NOT NULL);

ALTER TABLE businesses
    DROP CONSTRAINT IF EXISTS uk_businesses_whatsapp_sender_phone;

ALTER TABLE businesses
    ADD CONSTRAINT uk_businesses_whatsapp_sender_phone UNIQUE (whatsapp_sender_phone);

COMMIT;
