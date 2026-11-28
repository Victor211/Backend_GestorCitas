-- GS-PHONE-001 - Revisión de teléfonos de clientes antes de unificar su formato.
-- SOLO LECTURA: no modifica ningún dato. Ejecutar antes de gs_phone_002_normalize.sql.
--
-- Formato único: solo dígitos con código de país (como los entrega WhatsApp). Se quitan espacios,
-- "+", "-", "(", ")", "." y el prefijo "00". En negocios con zona horaria America/Asuncion, además,
-- 09XXXXXXXX y 59509XXXXXXXX pasan a 5959XXXXXXXX. Un teléfono con otros caracteres no se toca.

-- 1) Clientes cuyo teléfono cambiaría. "duplicado" = otro cliente del mismo negocio quedaría con el
--    mismo número: esos NO se convierten y hay que decidir cuál conservar.
WITH limpio AS (
    SELECT c.id, c.business_id, c.first_name, c.last_name, c.phone, c.active, b.timezone,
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
SELECT business_id, id AS customer_id, first_name, last_name, active,
       phone AS telefono_actual, nuevo AS telefono_nuevo, repetidos > 1 AS duplicado
FROM contado
WHERE nuevo <> phone OR repetidos > 1
ORDER BY business_id, nuevo, id;

-- 2) Cuántas citas tiene cada cliente duplicado, para decidir cuál conservar.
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
SELECT d.business_id, d.nuevo AS telefono, d.id AS customer_id, d.phone AS telefono_actual,
       count(a.id) AS citas, max(a.start_at) AS ultima_cita
FROM contado d
LEFT JOIN appointments a ON a.customer_id = d.id
WHERE d.repetidos > 1
GROUP BY d.business_id, d.nuevo, d.id, d.phone
ORDER BY d.business_id, d.nuevo, d.id;
