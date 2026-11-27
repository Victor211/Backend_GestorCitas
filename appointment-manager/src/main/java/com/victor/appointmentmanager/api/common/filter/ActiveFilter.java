package com.victor.appointmentmanager.api.common.filter;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.Locale;

/** Filtro de estado para listados: {@code active=true|false|all}. Sin valor equivale a solo activos. */
public enum ActiveFilter {
    ACTIVE,
    INACTIVE,
    ALL;

    public static ActiveFilter parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return ACTIVE;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "true" -> ACTIVE;
            case "false" -> INACTIVE;
            case "all" -> ALL;
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "El parámetro 'active' debe ser true, false o all");
        };
    }
}
