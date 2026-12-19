package com.victor.appointmentmanager.api.modules.whatsapp.entity;

import com.victor.appointmentmanager.api.common.entity.BaseEntity;
import com.victor.appointmentmanager.api.modules.whatsapp.enums.YCloudEventStatus;
import com.victor.appointmentmanager.api.modules.whatsapp.enums.YCloudReplyState;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/**
 * Evento de webhook de YCloud admitido. Funciona como cola durable: se inserta antes de responder
 * 200 y se procesa después. {@code customerPhone} y {@code content} y
 * {@code replyText} se borran al terminar bien; en los FAILED se conservan para revisarlos.
 *
 * <p>{@code wamid} y {@code providerMessageId} se completan únicamente en mensajes entrantes: un mismo
 * mensaje saliente genera varios eventos de estado, así que en esos quedan en null.
 */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "ycloud_webhook_events",
        uniqueConstraints = {
                @UniqueConstraint(name = "uk_ycloud_events_event_id", columnNames = "event_id"),
                @UniqueConstraint(name = "uk_ycloud_events_business_wamid",
                        columnNames = {"business_id", "wamid"}),
                @UniqueConstraint(name = "uk_ycloud_events_business_message_id",
                        columnNames = {"business_id", "provider_message_id"})
        },
        indexes = @Index(name = "idx_ycloud_events_status_next_attempt",
                columnList = "processing_status, next_attempt_at"))
public class YCloudWebhookEvent extends BaseEntity {

    @Column(name = "event_id", nullable = false)
    private String eventId;

    @Column(name = "event_type", nullable = false, length = 100)
    private String eventType;

    @Column(name = "business_id", nullable = false)
    private Long businessId;

    @Column(name = "wamid")
    private String wamid;

    @Column(name = "provider_message_id")
    private String providerMessageId;

    @Column(name = "customer_phone", length = 30)
    private String customerPhone;

    @Column(columnDefinition = "TEXT")
    private String content;

    /** Datos no sensibles del resultado: estado de entrega, código de error o causa del fallo. */
    @Column(length = 500)
    private String detail;

    @Enumerated(EnumType.STRING)
    @Column(name = "processing_status", nullable = false, length = 20)
    private YCloudEventStatus processingStatus;

    @Column(nullable = false)
    private int attempts;

    @Column(name = "next_attempt_at", nullable = false)
    private Instant nextAttemptAt;

    /** Fecha del mensaje según WhatsApp; define si todavía corresponde responderlo. */
    @Column(name = "send_time")
    private Instant sendTime;

    /** Solo en mensajes entrantes; {@code null} hasta que el mensaje está en el historial. */
    @Enumerated(EnumType.STRING)
    @Column(name = "reply_state", length = 20)
    private YCloudReplyState replyState;

    @Column(name = "reply_text", columnDefinition = "TEXT")
    private String replyText;

    @Column(name = "processed_at")
    private Instant processedAt;

}
