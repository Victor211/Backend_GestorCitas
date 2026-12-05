package com.victor.appointmentmanager.api.shared.enums;

/**
 * Qué reserva el cliente en el negocio. No cambia el modelo de datos (los recursos siguen siendo
 * {@code Employee} y lo que se reserva {@code Service}), solo cómo se asignan y cómo se nombran.
 */
public enum BusinessType {

    /** Turnos con un profesional (peluquería, consultorio...). El cliente puede elegir con quién. */
    APPOINTMENTS,

    /**
     * Alquiler de espacios (canchas, salones). Cada {@code Employee} es un espacio y cada
     * {@code Service} el tipo de espacio con su duración y precio. El espacio libre se asigna solo.
     */
    SPACE_RENTAL;

    public static BusinessType orDefault(BusinessType type) {
        return type != null ? type : APPOINTMENTS;
    }

}
