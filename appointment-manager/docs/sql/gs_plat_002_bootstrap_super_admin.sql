-- GS-PLAT-002 - Alta MANUAL del negocio interno AVNEX y del primer SUPER_ADMIN.
-- NO se ejecuta automáticamente. NO contiene contraseñas ni hashes. Requiere haber aplicado antes
-- gs_plat_001_super_admin_role.sql. Requiere psql 13 o superior (usa \if y :{?variable}).
--
-- 1) Generar el hash BCrypt localmente (la contraseña nunca viaja en este archivo). Ejemplo con htpasswd
--    (Apache utils), que pide la contraseña por prompt:
--        htpasswd -nBC 10 "" | tr -d ':\n' | sed 's/$2y/$2a/'
--    (Spring acepta $2a/$2b/$2y.)
--
-- 2) Ejecutar con psql pasando los datos por variables (no editar este archivo). NO usar -a, -e ni -b
--    (harían eco de las sentencias, incluido el hash). Ejemplo:
--        psql "$DATABASE_URL" -X \
--          -v admin_email='admin@tu-dominio.com' \
--          -v admin_first='Nombre' -v admin_last='Apellido' \
--          -v admin_hash="$ADMIN_HASH" \
--          -f gs_plat_002_bootstrap_super_admin.sql
--    Mantener el hash en una variable de entorno y evitar que quede en el historial de la shell.
--    El código de salida es 0 solo si todo terminó bien; ante cualquier error es distinto de 0 y la
--    transacción se revierte.
--
-- Idempotente: si el negocio AVNEX o el email ya existen, no duplica ni modifica nada.
--
-- Nota: psql NO sustituye variables dentro de bloques DO $$ ... $$ ni de cualquier literal entre
-- dólares. Por eso la validación se hace con SELECT ... \gset y \if (psql), y los errores se provocan
-- con un DO cuyo texto NO contiene el hash.

\set ON_ERROR_STOP on
-- VERBOSITY terse: los errores no incluyen DETAIL (p. ej. "Failing row contains ..." mostraría el hash).
\set VERBOSITY terse

-- 1) Variables obligatorias (fuera de la transacción: no se ha tocado nada todavía).
\if :{?admin_email}
\else
    DO $$ BEGIN RAISE EXCEPTION 'Falta -v admin_email'; END $$;
\endif
\if :{?admin_first}
\else
    DO $$ BEGIN RAISE EXCEPTION 'Falta -v admin_first'; END $$;
\endif
\if :{?admin_last}
\else
    DO $$ BEGIN RAISE EXCEPTION 'Falta -v admin_last'; END $$;
\endif
\if :{?admin_hash}
\else
    DO $$ BEGIN RAISE EXCEPTION 'Falta -v admin_hash'; END $$;
\endif

-- 2) Validación de formato. Los booleanos se calculan con SELECT (psql sí sustituye variables aquí) y
--    se guardan con \gset; la consulta no falla ni imprime el hash. BCrypt = 60 caracteres:
--    $2a$NN$ + 53 caracteres del alfabeto ./A-Za-z0-9
SELECT (:'admin_hash' ~ '^\$2[aby]\$[0-9]{2}\$[./A-Za-z0-9]{53}$') AS hash_ok,
       (:'admin_email' ~ '^[^@\s]+@[^@\s]+$' AND length(:'admin_email') <= 150) AS email_ok,
       (length(btrim(:'admin_first')) BETWEEN 1 AND 100
        AND length(btrim(:'admin_last')) BETWEEN 1 AND 100) AS names_ok
\gset

\if :hash_ok
\else
    DO $$ BEGIN RAISE EXCEPTION 'admin_hash no es un hash BCrypt valido'; END $$;
\endif
\if :email_ok
\else
    DO $$ BEGIN RAISE EXCEPTION 'admin_email no es un email valido (max 150)'; END $$;
\endif
\if :names_ok
\else
    DO $$ BEGIN RAISE EXCEPTION 'admin_first/admin_last deben tener entre 1 y 100 caracteres'; END $$;
\endif

-- 3) Escritura: una sola transacción. Con ON_ERROR_STOP, cualquier error termina psql con código != 0
--    y la conexión se cierra con la transacción sin confirmar (rollback).
BEGIN;

-- Negocio interno (se identifica por nombre; sin WhatsApp asociado).
INSERT INTO businesses (name, timezone, active, created_at, updated_at)
SELECT 'AVNEX', 'America/Asuncion', true, now(), now()
WHERE NOT EXISTS (SELECT 1 FROM businesses WHERE name = 'AVNEX');

INSERT INTO users (first_name, last_name, email, password, role, business_id, active, created_at, updated_at)
SELECT btrim(:'admin_first'), btrim(:'admin_last'), lower(btrim(:'admin_email')), :'admin_hash', 'SUPER_ADMIN',
       (SELECT id FROM businesses WHERE name = 'AVNEX' ORDER BY id LIMIT 1), true, now(), now()
WHERE NOT EXISTS (SELECT 1 FROM users WHERE lower(email) = lower(btrim(:'admin_email')));

-- Verificación sin mostrar el hash.
SELECT u.id, u.email, u.role, u.active, b.name AS business
FROM users u
         JOIN businesses b ON b.id = u.business_id
WHERE u.role = 'SUPER_ADMIN';

COMMIT;
