-- GS-DELETE-001 - Verificaciones de SOLO LECTURA previas a usar la eliminación definitiva en producción.
-- No contiene DDL ni DML: únicamente SELECT sobre catálogos y tablas. Ejecutar manualmente y revisar el
-- resultado antes de habilitar el uso de los endpoints /permanent. Ajustar "public" si se usa otro schema.

-- 1) Foreign Keys reales hacia customers / employees / services y entre tablas relacionadas.
--    Esperado: appointments con FK a customers, employees y services; employee_services con FK a
--    employees y services; employee_schedules con FK a employees. Si falta alguno, la verificación en
--    Java sigue protegiendo, pero el motor NO frenaría un borrado que deje filas huérfanas.
SELECT con.conrelid::regclass   AS tabla,
       con.conname              AS constraint_name,
       pg_get_constraintdef(con.oid) AS definicion
FROM pg_constraint con
WHERE con.contype = 'f'
  AND con.connamespace = 'public'::regnamespace
  AND (con.confrelid::regclass::text IN ('customers', 'employees', 'services')
       OR con.conrelid::regclass::text IN ('conversation_messages', 'conversation_states', 'conversations'))
ORDER BY 1, 2;

-- 2) Acciones ON DELETE de esos FK (a = NO ACTION, r = RESTRICT, c = CASCADE, n = SET NULL, d = SET DEFAULT).
--    Esperado: ninguna 'c' (cascade) sobre appointments.
SELECT con.conrelid::regclass AS tabla, con.conname, con.confdeltype AS on_delete
FROM pg_constraint con
WHERE con.contype = 'f'
  AND con.connamespace = 'public'::regnamespace
  AND con.confrelid::regclass::text IN ('customers', 'employees', 'services')
ORDER BY 1, 2;

-- 3) Restricciones UNIQUE e índices únicos.
SELECT tablename, indexname, indexdef
FROM pg_indexes
WHERE schemaname = 'public'
  AND tablename IN ('services', 'employees', 'customers', 'employee_services', 'employee_schedules',
                    'conversations', 'conversation_states')
  AND indexdef ILIKE '%UNIQUE%'
ORDER BY tablename, indexname;

-- 4) Nulabilidad de las columnas que se desvinculan (esperado: is_nullable = YES en las tres).
SELECT table_name, column_name, is_nullable
FROM information_schema.columns
WHERE table_schema = 'public'
  AND column_name = 'customer_id'
  AND table_name IN ('conversations', 'conversation_messages', 'conversation_states')
ORDER BY table_name;

-- 5) Referencias huérfanas existentes (esperado: 0 en todas).
SELECT 'appointments->customers' AS referencia, count(*) AS huerfanas
FROM appointments a LEFT JOIN customers c ON c.id = a.customer_id WHERE c.id IS NULL
UNION ALL
SELECT 'appointments->employees', count(*)
FROM appointments a LEFT JOIN employees e ON e.id = a.employee_id WHERE e.id IS NULL
UNION ALL
SELECT 'appointments->services', count(*)
FROM appointments a LEFT JOIN services s ON s.id = a.service_id WHERE s.id IS NULL
UNION ALL
SELECT 'employee_services->employees', count(*)
FROM employee_services es LEFT JOIN employees e ON e.id = es.employee_id WHERE e.id IS NULL
UNION ALL
SELECT 'employee_services->services', count(*)
FROM employee_services es LEFT JOIN services s ON s.id = es.service_id WHERE s.id IS NULL
UNION ALL
SELECT 'employee_schedules->employees', count(*)
FROM employee_schedules sc LEFT JOIN employees e ON e.id = sc.employee_id WHERE e.id IS NULL
UNION ALL
SELECT 'conversations.customer_id->customers', count(*)
FROM conversations cv LEFT JOIN customers c ON c.id = cv.customer_id
WHERE cv.customer_id IS NOT NULL AND c.id IS NULL
UNION ALL
SELECT 'conversation_messages.customer_id->customers', count(*)
FROM conversation_messages m LEFT JOIN customers c ON c.id = m.customer_id
WHERE m.customer_id IS NOT NULL AND c.id IS NULL
UNION ALL
SELECT 'conversation_states.customer_id->customers', count(*)
FROM conversation_states s LEFT JOIN customers c ON c.id = s.customer_id
WHERE s.customer_id IS NOT NULL AND c.id IS NULL;

-- 6) Registros con active NULL (el código los trata como inactivos; no aparecen en listados activos/inactivos).
SELECT 'services' AS tabla, count(*) AS active_null FROM services WHERE active IS NULL
UNION ALL SELECT 'employees', count(*) FROM employees WHERE active IS NULL
UNION ALL SELECT 'customers', count(*) FROM customers WHERE active IS NULL
UNION ALL SELECT 'employee_schedules', count(*) FROM employee_schedules WHERE active IS NULL;

-- 7) Candidatos a eliminación definitiva (informativo): inactivos sin ninguna dependencia.
SELECT 'services' AS tipo, s.id, s.business_id
FROM services s
WHERE s.active IS NOT TRUE
  AND NOT EXISTS (SELECT 1 FROM appointments a WHERE a.service_id = s.id)
  AND NOT EXISTS (SELECT 1 FROM employee_services es WHERE es.service_id = s.id)
UNION ALL
SELECT 'employees', e.id, e.business_id
FROM employees e
WHERE e.active IS NOT TRUE
  AND NOT EXISTS (SELECT 1 FROM appointments a WHERE a.employee_id = e.id);
