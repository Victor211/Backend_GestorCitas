package com.victor.appointmentmanager.api.modules.whatsapp.repository;

/** Lo mínimo de un evento pendiente para repartirlo: su id y de qué conversación es. */
public record YCloudDueEvent(Long id, Long businessId, String customerPhone, String eventType) {
}
