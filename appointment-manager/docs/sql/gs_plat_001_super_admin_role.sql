-- GS-PLAT-001 - Rol SUPER_ADMIN (administrador general de AVNEX).
-- Hibernate crea un CHECK sobre users.role con los valores del enum vigentes al crear la tabla y
-- ddl-auto=update NO lo modifica. Sin este script, insertar un SUPER_ADMIN falla con violación de CHECK.
-- Idempotente y NO modifica filas. Compatible hacia atrás (los roles existentes siguen permitidos).
--
-- Orden de despliegue: (1) aplicar este script, (2) desplegar la aplicación.
-- NO ejecutar sin respaldo previo. Probar primero en una copia/staging.

BEGIN;

DO $$
DECLARE
    c RECORD;
BEGIN
    FOR c IN
        SELECT con.conname
        FROM pg_constraint con
                 JOIN pg_class rel ON rel.oid = con.conrelid
                 JOIN pg_namespace ns ON ns.oid = rel.relnamespace
        WHERE rel.relname = 'users'
          AND ns.nspname = current_schema()
          AND con.contype = 'c'
          AND pg_get_constraintdef(con.oid) ILIKE '%role%'
    LOOP
        EXECUTE format('ALTER TABLE users DROP CONSTRAINT %I', c.conname);
    END LOOP;
END
$$;

ALTER TABLE users
    ADD CONSTRAINT users_role_check CHECK (role IN ('OWNER', 'ADMIN', 'STAFF', 'SUPER_ADMIN'));

COMMIT;
