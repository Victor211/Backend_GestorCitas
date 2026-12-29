package com.victor.appointmentmanager.api.modules.whatsapp.dto.ycloud.webhook;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/** Mensaje saliente informado por {@code whatsapp.message.updated}. Solo se leen los campos sin contenido. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record YCloudMessageUpdate(String id, String wamid, String wabaId, String from, String to,
                                  String status, String errorCode, String externalId,
                                  String type, YCloudInboundMessage.Text text, String sendTime, String createTime) {
}
