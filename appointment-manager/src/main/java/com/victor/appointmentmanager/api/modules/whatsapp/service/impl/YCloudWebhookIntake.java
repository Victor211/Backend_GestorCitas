package com.victor.appointmentmanager.api.modules.whatsapp.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.victor.appointmentmanager.api.common.util.E164;
import com.victor.appointmentmanager.api.modules.whatsapp.dto.ycloud.webhook.YCloudInboundMessage;
import com.victor.appointmentmanager.api.modules.whatsapp.dto.ycloud.webhook.YCloudMessageUpdate;
import com.victor.appointmentmanager.api.modules.whatsapp.dto.ycloud.webhook.YCloudWebhookPayload;
import com.victor.appointmentmanager.api.modules.whatsapp.entity.YCloudWebhookEvent;
import com.victor.appointmentmanager.api.modules.whatsapp.enums.YCloudEventStatus;
import com.victor.appointmentmanager.api.modules.whatsapp.repository.YCloudWebhookEventRepository;
import com.victor.appointmentmanager.api.shared.entity.Business;
import com.victor.appointmentmanager.api.shared.repository.BusinessRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Admisión de eventos de YCloud, ya con la firma validada: decide qué hacer con cada uno y deja
 * guardado en la base lo que haya que procesar. Si el guardado falla, la excepción se propaga para
 * que el webhook no responda 200 y YCloud reintente.
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class YCloudWebhookIntake {

    public enum Result {
        /** Guardado ahora, pendiente de procesar. */
        QUEUED,
        /** Estado de entrega registrado; no requiere procesamiento posterior. */
        RECORDED,
        DUPLICATE,
        IGNORED,
        INVALID
    }

    static final String INBOUND_MESSAGE = "whatsapp.inbound_message.received";
    static final String MESSAGE_UPDATED = "whatsapp.message.updated";
    static final String SMB_HISTORY = "whatsapp.smb.history";

    private static final String TEXT_TYPE = "text";
    private static final int MAX_ID_LENGTH = 255;
    private static final Pattern SAFE_TOKEN = Pattern.compile("[A-Za-z0-9_.:=+/-]{1,128}");

    private final ObjectMapper objectMapper;
    private final BusinessRepository businessRepository;
    private final YCloudWebhookEventRepository eventRepository;
    private final YCloudEchoProcessor echoProcessor;

    public Result admit(byte[] rawBody) {
        YCloudWebhookPayload payload;
        try {
            payload = objectMapper.readValue(rawBody, YCloudWebhookPayload.class);
        } catch (IOException ex) {
            // Sin el detalle de Jackson: puede incluir fragmentos del mensaje.
            log.warn("Webhook de YCloud con un cuerpo que no es un evento JSON válido");
            return Result.INVALID;
        }
        if (payload == null || !isId(payload.id()) || !StringUtils.hasText(payload.type())) {
            log.warn("Webhook de YCloud sin id o sin tipo de evento");
            return Result.INVALID;
        }

        if (YCloudEchoProcessor.isEcho(payload.type())) {
            return admitEcho(payload);
        }
        return switch (payload.type()) {
            case INBOUND_MESSAGE -> admitInboundMessage(payload);
            case MESSAGE_UPDATED -> admitMessageUpdate(payload);
            case SMB_HISTORY -> {
                log.debug("Evento histórico de YCloud ignorado. eventId={}", safe(payload.id()));
                yield Result.IGNORED;
            }
            default -> {
                log.info("Evento de YCloud no soportado, se ignora. type={}, eventId={}",
                        safe(payload.type()), safe(payload.id()));
                yield Result.IGNORED;
            }
        };
    }

    private Result admitInboundMessage(YCloudWebhookPayload payload) {
        YCloudInboundMessage message = payload.whatsappInboundMessage();
        if (message == null || !StringUtils.hasText(message.to()) || !StringUtils.hasText(message.type())
                || (!isId(message.id()) && !isId(message.wamid()))) {
            log.warn("Mensaje entrante de YCloud sin los campos obligatorios. eventId={}", safe(payload.id()));
            return Result.INVALID;
        }

        Optional<Business> business = businessRepository.findActiveYCloudBusinessBySenderPhone(message.to());
        if (business.isEmpty()) {
            log.warn("Mensaje de YCloud para un número sin negocio YCLOUD activo. eventId={}", safe(payload.id()));
            return Result.IGNORED;
        }
        Long businessId = business.get().getId();

        if (!TEXT_TYPE.equals(message.type())) {
            log.info("Mensaje de YCloud de tipo no soportado, se ignora. type={}, businessId={}, eventId={}",
                    safe(message.type()), businessId, safe(payload.id()));
            return Result.IGNORED;
        }
        if (message.text() == null || !StringUtils.hasText(message.text().body())) {
            log.warn("Mensaje de texto de YCloud sin text.body. eventId={}", safe(payload.id()));
            return Result.INVALID;
        }
        String customerPhone = E164.normalize(message.from());
        if (!E164.isValid(customerPhone)) {
            log.warn("Mensaje de YCloud sin un teléfono de remitente utilizable, se ignora. businessId={}, eventId={}",
                    businessId, safe(payload.id()));
            return Result.IGNORED;
        }

        YCloudWebhookEvent event = newEvent(payload, businessId, YCloudEventStatus.PENDING);
        event.setWamid(isId(message.wamid()) ? message.wamid() : null);
        event.setProviderMessageId(isId(message.id()) ? message.id() : null);
        event.setCustomerPhone(customerPhone);
        event.setContent(message.text().body());
        event.setSendTime(instantOf(message.sendTime()));
        return save(event, Result.QUEUED);
    }

    /**
     * Mensaje que salió del número del negocio ({@code from}) hacia un cliente ({@code to}). Se procesa
     * en el momento: detectar que una persona tomó la conversación no puede esperar detrás del bot.
     */
    private Result admitEcho(YCloudWebhookPayload payload) {
        YCloudMessageUpdate echo = payload.whatsappMessage();
        if (echo == null || !StringUtils.hasText(echo.from()) || (!isId(echo.id()) && !isId(echo.wamid()))) {
            log.warn("Eco de YCloud sin los campos obligatorios. eventId={}", safe(payload.id()));
            return Result.INVALID;
        }
        Optional<Business> business = businessRepository.findActiveYCloudBusinessBySenderPhone(echo.from());
        if (business.isEmpty()) {
            log.warn("Eco de YCloud para un número sin negocio YCLOUD activo. eventId={}", safe(payload.id()));
            return Result.IGNORED;
        }
        String customerPhone = E164.normalize(echo.to());
        if (!E164.isValid(customerPhone)) {
            log.warn("Eco de YCloud sin un teléfono de destinatario utilizable, se ignora. businessId={}, eventId={}",
                    business.get().getId(), safe(payload.id()));
            return Result.IGNORED;
        }

        YCloudWebhookEvent event = newEvent(payload, business.get().getId(), YCloudEventStatus.PENDING);
        event.setWamid(isId(echo.wamid()) ? echo.wamid() : null);
        event.setProviderMessageId(isId(echo.id()) ? echo.id() : null);
        event.setCustomerPhone(customerPhone);
        boolean isText = TEXT_TYPE.equals(echo.type()) && echo.text() != null
                && StringUtils.hasText(echo.text().body());
        event.setContent(isText ? echo.text().body()
                : WhatsAppWebhookServiceImpl.unsupportedPlaceholder(echo.type()));
        Instant sentAt = instantOf(echo.sendTime());
        if (sentAt == null) {
            sentAt = instantOf(echo.createTime());
        }
        event.setSendTime(sentAt != null ? sentAt : instantOf(payload.createTime()));

        Result result = save(event, Result.QUEUED);
        if (result == Result.QUEUED) {
            echoProcessor.process(event.getId());
        }
        return result;
    }

    private Result admitMessageUpdate(YCloudWebhookPayload payload) {
        YCloudMessageUpdate update = payload.whatsappMessage();
        if (update == null || !StringUtils.hasText(update.from()) || !StringUtils.hasText(update.status())) {
            log.warn("Estado de mensaje de YCloud sin los campos obligatorios. eventId={}", safe(payload.id()));
            return Result.INVALID;
        }

        Optional<Business> business = businessRepository.findActiveYCloudBusinessBySenderPhone(update.from());
        if (business.isEmpty()) {
            log.warn("Estado de YCloud para un número sin negocio YCLOUD activo. eventId={}", safe(payload.id()));
            return Result.IGNORED;
        }

        String detail = "status=" + safe(update.status()) + " errorCode=" + safe(update.errorCode())
                + " wamid=" + safe(update.wamid()) + " id=" + safe(update.id());
        YCloudWebhookEvent event = newEvent(payload, business.get().getId(), YCloudEventStatus.PROCESSED);
        event.setDetail(detail);
        event.setProcessedAt(Instant.now());
        Result result = save(event, Result.RECORDED);
        if (result == Result.RECORDED) {
            if ("failed".equalsIgnoreCase(update.status())) {
                log.warn("YCloud informó un mensaje fallido. businessId={}, {}", event.getBusinessId(), detail);
            } else {
                log.info("Estado de entrega de YCloud. businessId={}, {}", event.getBusinessId(), detail);
            }
        }
        return result;
    }

    private static YCloudWebhookEvent newEvent(YCloudWebhookPayload payload, Long businessId,
                                               YCloudEventStatus status) {
        YCloudWebhookEvent event = new YCloudWebhookEvent();
        event.setEventId(payload.id());
        event.setEventType(payload.type());
        event.setBusinessId(businessId);
        event.setProcessingStatus(status);
        event.setNextAttemptAt(Instant.now());
        return event;
    }

    private Result save(YCloudWebhookEvent event, Result onSaved) {
        if (alreadyAdmitted(event)) {
            return Result.DUPLICATE;
        }
        try {
            eventRepository.saveAndFlush(event);
            return onSaved;
        } catch (DataIntegrityViolationException ex) {
            // Dos entregas simultáneas pasan juntas la comprobación de arriba y la restricción única
            // deja entrar a una sola. Cualquier otra violación se propaga.
            if (alreadyAdmitted(event)) {
                return Result.DUPLICATE;
            }
            throw ex;
        }
    }

    private boolean alreadyAdmitted(YCloudWebhookEvent event) {
        return eventRepository.existsByEventId(event.getEventId())
                || (event.getWamid() != null
                        && eventRepository.existsByBusinessIdAndWamid(event.getBusinessId(), event.getWamid()))
                || (event.getProviderMessageId() != null
                        && eventRepository.existsByBusinessIdAndProviderMessageId(
                                event.getBusinessId(), event.getProviderMessageId()));
    }

    /** {@code null} si no vino o no es una fecha: ese mensaje se guarda pero no activa el bot. */
    private static Instant instantOf(String value) {
        if (!StringUtils.hasText(value)) {
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException ex) {
            return null;
        }
    }

    private static boolean isId(String value) {
        return StringUtils.hasText(value) && value.length() <= MAX_ID_LENGTH;
    }

    /** Los valores que vienen de afuera solo llegan a un log o a {@code detail} si parecen un identificador. */
    private static String safe(String value) {
        if (value == null) {
            return "-";
        }
        return SAFE_TOKEN.matcher(value).matches() ? value : "?";
    }

}
