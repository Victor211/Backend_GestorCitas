package com.victor.appointmentmanager.api.modules.whatsapp.dto.ycloud;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * Respuesta de YCloud a un envío. {@code id} es el identificador interno de YCloud y {@code wamid} el
 * del mensaje en WhatsApp, que puede no venir todavía. Un mensaje aceptado no está entregado: la
 * entrega se informa después por webhook.
 */
@Getter
@Setter
@NoArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class YCloudSendMessageResponse {

    private String id;
    private String wamid;
    private String wabaId;
    private String from;
    private String to;
    private String type;
    private String status;
    private String errorCode;
    private String errorMessage;
    private JsonNode whatsappApiError;

}
