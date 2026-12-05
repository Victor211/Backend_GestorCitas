-- GS-RENT-002 - Reservas de varias horas en alquiler de espacios.
-- (1) "appointments.units": horas (o bloques del tipo de espacio) reservadas; 1 en un turno. Las
--     citas existentes quedan con 1.
-- (2) "appointments.total_price": precio total al momento de reservar (precio por unidades). Las citas
--     existentes quedan en NULL y la API informa para ellas el precio del servicio.
-- (3) "conversation_states.pending_units": horas pedidas en una conversación de WhatsApp en curso.
-- Solo agrega columnas; no borra ni reescribe datos. Idempotente.
--
-- Orden de despliegue: (1) aplicar este script, (2) desplegar la aplicación. Requiere
-- gs_rent_001_space_rental.sql.

BEGIN;

ALTER TABLE appointments
    ADD COLUMN IF NOT EXISTS units INTEGER NOT NULL DEFAULT 1;

ALTER TABLE appointments
    ADD COLUMN IF NOT EXISTS total_price NUMERIC(10, 2);

ALTER TABLE appointments
    DROP CONSTRAINT IF EXISTS appointments_units_check;

ALTER TABLE appointments
    ADD CONSTRAINT appointments_units_check CHECK (units >= 1);

ALTER TABLE conversation_states
    ADD COLUMN IF NOT EXISTS pending_units INTEGER;

COMMIT;
