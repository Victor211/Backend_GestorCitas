package com.victor.appointmentmanager.api.common.util;

import java.util.regex.Pattern;

/**
 * Números emisores de WhatsApp en formato internacional E.164 ({@code +595981123456}), que es como
 * los maneja YCloud. Es independiente de {@link PhoneNumbers}, que define el formato (solo dígitos)
 * de los teléfonos de clientes y conversaciones.
 */
public final class E164 {

    public static final String REGEX = "^\\+[1-9][0-9]{6,14}$";

    private static final Pattern VALID = Pattern.compile(REGEX);
    private static final Pattern SEPARATORS = Pattern.compile("[\\s\\-().]");
    private static final Pattern DIGITS = Pattern.compile("[0-9]+");

    private E164() {
    }

    /**
     * Quita separadores y agrega el {@code +} si el número viene solo con dígitos. No adivina códigos
     * de país: lo que no se puede llevar a E.164 (por ejemplo {@code 0981123456}) se devuelve sin
     * cambios, para que la validación lo rechace. Un texto vacío equivale a {@code null}.
     */
    public static String normalize(String phone) {
        if (phone == null || phone.isBlank()) {
            return null;
        }
        String cleaned = SEPARATORS.matcher(phone).replaceAll("");
        String candidate = DIGITS.matcher(cleaned).matches() ? "+" + cleaned : cleaned;
        return isValid(candidate) ? candidate : phone.trim();
    }

    public static boolean isValid(String phone) {
        return phone != null && VALID.matcher(phone).matches();
    }

}
