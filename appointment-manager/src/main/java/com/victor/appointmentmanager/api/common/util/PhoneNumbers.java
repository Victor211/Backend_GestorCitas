package com.victor.appointmentmanager.api.common.util;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Formato único de los teléfonos de clientes: solo dígitos con código de país, que es como los entrega
 * WhatsApp ({@code 595981123456}). La conversión del formato local {@code 09...} solo vale para negocios
 * de Paraguay.
 */
public final class PhoneNumbers {

    public static final String PARAGUAY_TIMEZONE = "America/Asuncion";

    private static final Pattern SEPARATORS = Pattern.compile("[\\s+\\-().]");
    private static final Pattern DIGITS = Pattern.compile("\\d+");
    /** Celular paraguayo en cualquiera de sus escrituras: 09..., 5959... o 59509... */
    private static final Pattern PARAGUAYAN_MOBILE = Pattern.compile("^(?:0|5950?)(9\\d{8})$");

    private PhoneNumbers() {
    }

    /**
     * Teléfono tal como debe guardarse. Si el texto contiene algo más que dígitos y separadores, no se
     * interpreta y se devuelve sin cambios (solo sin espacios en los extremos).
     */
    public static String normalize(String phone, String businessTimezone) {
        if (phone == null) {
            return null;
        }
        String digits = digitsOf(phone);
        if (digits == null) {
            return phone.trim();
        }
        if (PARAGUAY_TIMEZONE.equals(businessTimezone)) {
            Matcher mobile = PARAGUAYAN_MOBILE.matcher(digits);
            if (mobile.matches()) {
                return "595" + mobile.group(1);
            }
        }
        return digits;
    }

    /**
     * Escrituras equivalentes válidas para cualquier negocio, comparables contra un teléfono guardado
     * sin separadores. Vacío si el texto no es un teléfono.
     */
    public static Set<String> equivalents(String phone) {
        String digits = phone == null ? null : digitsOf(phone);
        if (digits == null) {
            return Set.of();
        }
        return new LinkedHashSet<>(java.util.List.of(digits, "00" + digits));
    }

    /** Escrituras equivalentes que solo se aceptan en negocios de Paraguay. */
    public static Set<String> paraguayanEquivalents(String phone) {
        String digits = phone == null ? null : digitsOf(phone);
        if (digits == null) {
            return Set.of();
        }
        Matcher mobile = PARAGUAYAN_MOBILE.matcher(digits);
        if (!mobile.matches()) {
            return Set.of();
        }
        String number = mobile.group(1);
        return new LinkedHashSet<>(java.util.List.of(
                "595" + number, "0" + number, "5950" + number, "00595" + number));
    }

    /** Solo dígitos, sin separadores ni el prefijo internacional "00"; {@code null} si no es un número. */
    private static String digitsOf(String phone) {
        String cleaned = SEPARATORS.matcher(phone).replaceAll("");
        if (!DIGITS.matcher(cleaned).matches()) {
            return null;
        }
        return cleaned.startsWith("00") && cleaned.length() > 2 ? cleaned.substring(2) : cleaned;
    }

}
