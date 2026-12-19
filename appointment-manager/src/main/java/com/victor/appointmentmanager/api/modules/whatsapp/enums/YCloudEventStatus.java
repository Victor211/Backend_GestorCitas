package com.victor.appointmentmanager.api.modules.whatsapp.enums;

public enum YCloudEventStatus {
    /** Admitido y guardado, todavía sin procesar. */
    PENDING,
    PROCESSED,
    /** Guardado, pero al procesarlo el negocio ya no estaba activo o ya no usaba YCloud. */
    IGNORED,
    /** Agotó los reintentos o chocó con un mensaje ajeno. Requiere revisión manual. */
    FAILED
}
