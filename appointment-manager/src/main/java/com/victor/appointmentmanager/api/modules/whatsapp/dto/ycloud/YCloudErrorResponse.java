package com.victor.appointmentmanager.api.modules.whatsapp.dto.ycloud;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/** Cuerpo de las respuestas 4xx/5xx de YCloud. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record YCloudErrorResponse(Error error) {

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Error(Integer status, String code, String message, String requestId) {
    }

}
