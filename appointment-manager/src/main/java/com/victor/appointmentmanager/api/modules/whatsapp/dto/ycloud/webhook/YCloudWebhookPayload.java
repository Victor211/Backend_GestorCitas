package com.victor.appointmentmanager.api.modules.whatsapp.dto.ycloud.webhook;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * Sobre común de los eventos de webhook de YCloud. Según el tipo de evento viene
 * {@code whatsappInboundMessage} (mensajes entrantes) o {@code whatsappMessage} (estados y ecos).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record YCloudWebhookPayload(String id, String type, String apiVersion, String createTime,
                                   YCloudInboundMessage whatsappInboundMessage,
                                   YCloudMessageUpdate whatsappMessage) {
}
