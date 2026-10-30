package com.victor.appointmentmanager.api.common.exception;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Builder;
import lombok.Getter;

import java.time.LocalDateTime;
import java.util.List;

@Getter
@Builder
public class ApiError {

    private final boolean success;
    private final String message;

    /** Código estable para que el cliente distinga causas (p. ej. SESSION_REPLACED). Solo se serializa si existe. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private final String code;

    @Builder.Default
    private final List<ValidationError> errors = List.of();

    @Builder.Default
    private final LocalDateTime timestamp = LocalDateTime.now();

    private final int status;
    private final String path;

}
