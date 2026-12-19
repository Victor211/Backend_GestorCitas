-- GS-YC-004 - Cola durable de eventos de webhook de YCloud.
-- Crea la tabla "ycloud_webhook_events". Hace falta una tabla nueva porque el webhook responde 200
-- antes de procesar: el mensaje tiene que quedar guardado para no perderse si el backend se reinicia,
-- y "whatsapp_inbound_events" (Meta) no tiene dónde guardar el contenido.
-- No toca ninguna tabla existente. Idempotente.
--
-- Orden de despliegue: (1) aplicar este script, (2) desplegar la aplicación.

BEGIN;

SET LOCAL lock_timeout = '5s';

CREATE TABLE IF NOT EXISTS ycloud_webhook_events (
    id                  BIGSERIAL PRIMARY KEY,
    created_at          TIMESTAMP(6) WITH TIME ZONE,
    updated_at          TIMESTAMP(6) WITH TIME ZONE,
    event_id            VARCHAR(255) NOT NULL,
    event_type          VARCHAR(100) NOT NULL,
    business_id         BIGINT       NOT NULL,
    wamid               VARCHAR(255),
    provider_message_id VARCHAR(255),
    customer_phone      VARCHAR(30),
    content             TEXT,
    detail              VARCHAR(500),
    processing_status   VARCHAR(20)  NOT NULL,
    attempts            INTEGER      NOT NULL DEFAULT 0,
    next_attempt_at     TIMESTAMP(6) WITH TIME ZONE NOT NULL,
    processed_at        TIMESTAMP(6) WITH TIME ZONE
);

ALTER TABLE ycloud_webhook_events
    DROP CONSTRAINT IF EXISTS ycloud_webhook_events_processing_status_check;
ALTER TABLE ycloud_webhook_events
    ADD CONSTRAINT ycloud_webhook_events_processing_status_check
        CHECK (processing_status IN ('PENDING', 'PROCESSED', 'IGNORED', 'FAILED'));

ALTER TABLE ycloud_webhook_events
    DROP CONSTRAINT IF EXISTS uk_ycloud_events_event_id;
ALTER TABLE ycloud_webhook_events
    ADD CONSTRAINT uk_ycloud_events_event_id UNIQUE (event_id);

ALTER TABLE ycloud_webhook_events
    DROP CONSTRAINT IF EXISTS uk_ycloud_events_business_wamid;
ALTER TABLE ycloud_webhook_events
    ADD CONSTRAINT uk_ycloud_events_business_wamid UNIQUE (business_id, wamid);

ALTER TABLE ycloud_webhook_events
    DROP CONSTRAINT IF EXISTS uk_ycloud_events_business_message_id;
ALTER TABLE ycloud_webhook_events
    ADD CONSTRAINT uk_ycloud_events_business_message_id UNIQUE (business_id, provider_message_id);

CREATE INDEX IF NOT EXISTS idx_ycloud_events_status_next_attempt
    ON ycloud_webhook_events (processing_status, next_attempt_at);

COMMIT;
