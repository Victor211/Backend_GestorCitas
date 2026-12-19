package com.victor.appointmentmanager.api.modules.whatsapp.dto.ycloud.webhook;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public record YCloudInboundMessage(String id, String wamid, String wabaId, String from, String to,
                                   String type, Text text, CustomerProfile customerProfile, String sendTime) {

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Text(String body) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CustomerProfile(String name) {
    }

}
