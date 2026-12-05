-- GS-DEPLOY-001 - Qué cambios de base ya tiene un entorno (local o producción).
-- SOLO LECTURA: no modifica nada. Ejecutar antes y después de aplicar scripts.
-- Cada fila dice si el cambio de un script está presente ("OK") o falta ("FALTA: ejecutar <script>").

WITH checks(orden, script, descripcion, presente) AS (
    VALUES
    (1, 'mvp2_conversation_history.sql', 'Tablas de historial de conversaciones',
        to_regclass('public.conversations') IS NOT NULL AND to_regclass('public.conversation_messages') IS NOT NULL),
    (2, 'mvp3_conversation_mode.sql', 'conversations.mode (BOT/HUMAN)',
        EXISTS (SELECT 1 FROM information_schema.columns WHERE table_name = 'conversations' AND column_name = 'mode')),
    (3, 'mvp3_phase2_manual_messages.sql', 'Mensajes manuales (sender_type HUMAN permitido)',
        NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conrelid = to_regclass('public.conversation_messages')
                    AND contype = 'c' AND pg_get_constraintdef(oid) ILIKE '%sender_type%'
                    AND pg_get_constraintdef(oid) NOT ILIKE '%HUMAN%')),
    (4, 'mvp3_conversation_archive.sql', 'conversations.archived_at',
        EXISTS (SELECT 1 FROM information_schema.columns WHERE table_name = 'conversations' AND column_name = 'archived_at')),
    (5, 'mvp3_service_option_selection.sql', 'conversation_states.offered_service_ids',
        EXISTS (SELECT 1 FROM information_schema.columns WHERE table_name = 'conversation_states' AND column_name = 'offered_service_ids')),
    (6, 'gs_bot_002_appointment_operations.sql', 'conversation_states.pending_operation (cancelar/reprogramar)',
        EXISTS (SELECT 1 FROM information_schema.columns WHERE table_name = 'conversation_states' AND column_name = 'pending_operation')),
    (7, 'gs_bot_003_main_menu.sql', 'conversation_states.menu_pending',
        EXISTS (SELECT 1 FROM information_schema.columns WHERE table_name = 'conversation_states' AND column_name = 'menu_pending')),
    (8, 'gs_usr_002_user_roles.sql + gs_plat_001_super_admin_role.sql', 'Roles OWNER, ADMIN, STAFF y SUPER_ADMIN',
        NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conrelid = 'users'::regclass AND contype = 'c'
                    AND pg_get_constraintdef(oid) ILIKE '%role%' AND pg_get_constraintdef(oid) NOT ILIKE '%SUPER_ADMIN%')),
    (9, 'gs_auth_002_single_session.sql', 'users.current_session_id',
        EXISTS (SELECT 1 FROM information_schema.columns WHERE table_name = 'users' AND column_name = 'current_session_id')),
    (10, 'gs_rent_001_space_rental.sql', 'businesses.business_type',
        EXISTS (SELECT 1 FROM information_schema.columns WHERE table_name = 'businesses' AND column_name = 'business_type')),
    (11, 'gs_rent_001_space_rental.sql', 'employees.last_name opcional',
        EXISTS (SELECT 1 FROM information_schema.columns WHERE table_name = 'employees' AND column_name = 'last_name'
                AND is_nullable = 'YES')),
    (12, 'gs_rent_002_rental_hours.sql', 'appointments.units y appointments.total_price',
        (SELECT count(*) FROM information_schema.columns WHERE table_name = 'appointments'
         AND column_name IN ('units', 'total_price')) = 2),
    (13, 'gs_rent_002_rental_hours.sql', 'appointments.units >= 1 (restricción)',
        EXISTS (SELECT 1 FROM pg_constraint WHERE conrelid = 'appointments'::regclass AND conname = 'appointments_units_check')),
    (14, 'gs_rent_002_rental_hours.sql', 'conversation_states.pending_units',
        EXISTS (SELECT 1 FROM information_schema.columns WHERE table_name = 'conversation_states' AND column_name = 'pending_units')),
    (15, 'gs_fix_001_service_name_per_business.sql', 'Sin UNIQUE (name) global en services',
        NOT EXISTS (SELECT 1 FROM pg_constraint c WHERE c.conrelid = 'services'::regclass AND c.contype = 'u'
                    AND c.conkey = ARRAY[(SELECT attnum FROM pg_attribute WHERE attrelid = 'services'::regclass
                                          AND attname = 'name')]::smallint[]))
)
SELECT orden, descripcion, CASE WHEN presente THEN 'OK' ELSE 'FALTA: ejecutar ' || script END AS estado
FROM checks
ORDER BY orden;

-- Opcional (formato de teléfonos, fase 5): cuántos teléfonos de clientes no están solo en dígitos.
-- Si es mayor que 0, revisar con gs_phone_001_readonly_checks.sql.
SELECT count(*) AS telefonos_con_formato_anterior
FROM customers
WHERE phone ~ '[^0-9]';

-- Ninguna transacción debe quedar abierta antes de desplegar (bloquearía al backend al arrancar).
SELECT count(*) AS transacciones_abiertas
FROM pg_stat_activity
WHERE state = 'idle in transaction' AND datname = current_database();
