-- GS-RENT-001 - Alquiler de espacios (canchas, salones).
-- (1) Agrega "businesses.business_type": APPOINTMENTS (turnos con profesionales, el comportamiento de
--     siempre) o SPACE_RENTAL. Las filas existentes quedan en APPOINTMENTS.
-- (2) Hace opcional "employees.last_name": un espacio ("Cancha 1", "Salón principal") no tiene apellido.
--     Hibernate (ddl-auto=update) no quita un NOT NULL existente, así que sin este paso crear un
--     espacio sin apellido falla con error de base de datos.
-- No borra ni reescribe datos. Idempotente.
--
-- Orden de despliegue: (1) aplicar este script, (2) desplegar la aplicación. La versión anterior
-- ignora la columna nueva.

BEGIN;

ALTER TABLE businesses
    ADD COLUMN IF NOT EXISTS business_type VARCHAR(20) NOT NULL DEFAULT 'APPOINTMENTS';

ALTER TABLE businesses
    DROP CONSTRAINT IF EXISTS businesses_business_type_check;

ALTER TABLE businesses
    ADD CONSTRAINT businesses_business_type_check
        CHECK (business_type IN ('APPOINTMENTS', 'SPACE_RENTAL'));

ALTER TABLE employees
    ALTER COLUMN last_name DROP NOT NULL;

COMMIT;

-- Para pasar un negocio a alquiler de espacios (o usar PUT /api/settings/business con
-- "businessType": "SPACE_RENTAL"):
--   UPDATE businesses SET business_type = 'SPACE_RENTAL' WHERE id = <id del negocio>;
