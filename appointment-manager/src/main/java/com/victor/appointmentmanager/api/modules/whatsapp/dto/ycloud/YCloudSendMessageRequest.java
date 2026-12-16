package com.victor.appointmentmanager.api.modules.whatsapp.dto.ycloud;

/** Cuerpo de {@code POST /whatsapp/messages/sendDirectly} para un mensaje de texto. */
public record YCloudSendMessageRequest(String from, String to, String type, YCloudTextContent text) {

    public static YCloudSendMessageRequest text(String from, String to, String body) {
        return new YCloudSendMessageRequest(from, to, "text", new YCloudTextContent(body));
    }

}
