-- GS-FIX-001 - El nombre de un servicio debe ser único por negocio, no en toda la plataforma.
-- Algunas bases conservan una restricción UNIQUE (name) en "services", de una versión anterior de la
-- entidad (Hibernate con ddl-auto=update nunca la quita). Con ella, si un negocio ya tiene un servicio
-- "Corte", ningún otro negocio puede crear uno con el mismo nombre (error 500).
-- La regla correcta, UNIQUE (business_id, name), ya existe y no se toca.
-- Solo elimina restricciones UNIQUE sobre la columna "name" sola. No modifica datos. Idempotente.

BEGIN;

DO $$
DECLARE
    stale RECORD;
BEGIN
    FOR stale IN
        SELECT c.conname
        FROM pg_constraint c
        WHERE c.conrelid = 'services'::regclass
          AND c.contype = 'u'
          AND c.conkey = ARRAY[(SELECT attnum FROM pg_attribute
                                WHERE attrelid = 'services'::regclass AND attname = 'name')]::smallint[]
    LOOP
        EXECUTE format('ALTER TABLE services DROP CONSTRAINT %I', stale.conname);
        RAISE NOTICE 'Eliminada la restricción %', stale.conname;
    END LOOP;
END $$;

-- Debe quedar solo la restricción (business_id, name):
SELECT conname, pg_get_constraintdef(oid) AS definicion
FROM pg_constraint
WHERE conrelid = 'services'::regclass AND contype = 'u';

COMMIT;
