-- GS-AUTH-002 - Sesión única por usuario (el último inicio de sesión gana).
-- Agrega "users.current_session_id": UUID (36 caracteres) de la única sesión vigente. El claim "sid" del
-- JWT debe coincidir con este valor; NULL significa "sin sesión activa" (logout, usuario desactivado,
-- o usuario que aún no inició sesión tras el despliegue).
--
-- Es idempotente, solo agrega una columna nullable y NO modifica ni elimina filas (contraseñas, roles y
-- demás datos quedan intactos). Con ddl-auto=update Hibernate también la crearía, pero en producción no
-- se debe depender de eso: aplicar este script explícitamente.
--
-- Orden de despliegue: (1) aplicar este script, (2) desplegar el nuevo JAR. Es compatible hacia atrás:
-- la versión anterior ignora la columna.
-- Efecto al desplegar: los JWT emitidos antes (sin "sid") dejan de ser válidos; todos los usuarios deben
-- iniciar sesión una vez más.
--
-- Verificación posterior:
--   SELECT column_name, data_type, character_maximum_length, is_nullable
--   FROM information_schema.columns
--   WHERE table_name = 'users' AND column_name = 'current_session_id';
--   -- Esperado: 1 fila: character varying | 36 | YES
--
-- Rollback (solo después de volver al JAR anterior):
--   ALTER TABLE users DROP COLUMN IF EXISTS current_session_id;

BEGIN;

ALTER TABLE users
    ADD COLUMN IF NOT EXISTS current_session_id VARCHAR(36);

COMMIT;
