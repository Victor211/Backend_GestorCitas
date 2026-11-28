-- GS-PHONE-002 - Unifica el formato de los teléfonos de clientes.
-- Aplica las reglas descritas en gs_phone_001_readonly_checks.sql. Modifica EXCLUSIVAMENTE
-- customers.phone. No toca clientes duplicados (los que quedarían con el mismo número que otro del
-- mismo negocio) ni los une. Idempotente.
--
-- Es opcional para que el bot funcione: la aplicación ya reconoce los formatos anteriores.
--
-- Antes de ejecutar: (1) respaldo de la base; (2) revisar la salida de gs_phone_001_readonly_checks.sql.
-- La consulta final muestra las filas modificadas; revisarlas y terminar con COMMIT o ROLLBACK.

BEGIN;

WITH limpio AS (
    SELECT c.id, c.business_id, c.phone, b.timezone,
           regexp_replace(c.phone, '[[:space:]+().-]', '', 'g') AS digitos
    FROM customers c
    JOIN businesses b ON b.id = c.business_id
),
unificado AS (
    SELECT limpio.*,
           CASE
               WHEN digitos !~ '^[0-9]+$' THEN phone
               WHEN timezone = 'America/Asuncion'
                    AND regexp_replace(digitos, '^00(?=.)', '') ~ '^(0|5950?)9[0-9]{8}$'
                   THEN '595' || right(digitos, 9)
               ELSE regexp_replace(digitos, '^00(?=.)', '')
           END AS nuevo
    FROM limpio
),
contado AS (
    SELECT unificado.*, count(*) OVER (PARTITION BY business_id, nuevo) AS repetidos
    FROM unificado
)
UPDATE customers c
SET phone = contado.nuevo,
    updated_at = now()
FROM contado
WHERE c.id = contado.id
  AND contado.repetidos = 1
  AND contado.nuevo <> c.phone
RETURNING c.business_id, c.id AS customer_id, contado.phone AS telefono_anterior, c.phone AS telefono_nuevo;

-- Revisar las filas devueltas y ejecutar COMMIT; (o ROLLBACK; para descartar).
