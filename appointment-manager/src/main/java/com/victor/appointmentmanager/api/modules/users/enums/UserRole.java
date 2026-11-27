package com.victor.appointmentmanager.api.modules.users.enums;

public enum UserRole {
    OWNER,
    ADMIN,
    STAFF,
    /** Administrador general de AVNEX. Nunca asignable por registro público ni por un OWNER. */
    SUPER_ADMIN
}
