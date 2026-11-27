package com.victor.appointmentmanager.api.security;

/**
 * Códigos estables de ApiError.code para los 401 emitidos por la cadena de seguridad.
 * El frontend se apoya en ellos (p. ej. SESSION_REPLACED), por lo que no deben renombrarse.
 */
public enum AuthErrorCode {

    UNAUTHENTICATED("No autenticado. El token es ausente, inválido o expiró."),
    TOKEN_EXPIRED("La sesión expiró. Inicie sesión nuevamente."),
    TOKEN_INVALID("Token inválido. Inicie sesión nuevamente."),
    SESSION_REPLACED("La sesión fue cerrada o iniciada en otro dispositivo. Inicie sesión nuevamente."),
    USER_DISABLED("El usuario está desactivado."),
    BUSINESS_DISABLED("El negocio asociado a este usuario está inactivo.");

    private final String message;

    AuthErrorCode(String message) {
        this.message = message;
    }

    public String getMessage() {
        return message;
    }

}
