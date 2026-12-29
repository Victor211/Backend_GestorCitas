package com.victor.appointmentmanager.api.modules.whatsapp.service.impl;

import com.victor.appointmentmanager.api.common.util.PhoneNumbers;
import com.victor.appointmentmanager.api.modules.conversations.entity.ConversationMessage;
import com.victor.appointmentmanager.api.modules.conversations.enums.MessageDirection;
import com.victor.appointmentmanager.api.modules.conversations.repository.ConversationMessageRepository;
import com.victor.appointmentmanager.api.modules.conversations.service.ConversationMessageService;
import com.victor.appointmentmanager.api.modules.whatsapp.client.OutboundSendGuard;
import com.victor.appointmentmanager.api.modules.whatsapp.client.WhatsAppSender;
import com.victor.appointmentmanager.api.modules.whatsapp.entity.YCloudWebhookEvent;
import com.victor.appointmentmanager.api.modules.whatsapp.enums.YCloudEventStatus;
import com.victor.appointmentmanager.api.modules.whatsapp.repository.YCloudWebhookEventRepository;
import com.victor.appointmentmanager.api.shared.entity.Business;
import com.victor.appointmentmanager.api.shared.enums.WhatsAppProvider;
import com.victor.appointmentmanager.api.shared.repository.BusinessRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Procesa los ecos de coexistencia: mensajes que salieron del número del negocio y que YCloud avisa.
 * Si el mensaje no lo envió AVNEX, lo escribió una persona desde WhatsApp Business: se guarda en el
 * historial y esa conversación pasa a modo HUMAN.
 *
 * <p>El origen se decide solo por identificadores (wamid o id de YCloud) contra el historial, nunca
 * por el texto. Solo usa la base de datos, así que no espera detrás del bot.</p>
 */
@Service
@Slf4j
public class YCloudEchoProcessor {

    /** Los dos nombres que la documentación de YCloud usa para un mensaje enviado desde la app. */
    static final Set<String> EVENT_TYPES = Set.of("whatsapp.smb.message.echoes", "whatsapp.smb.message.created");

    static final Duration SEND_IN_PROGRESS_DELAY = Duration.ofSeconds(5);
    private static final int MAX_HISTORY_ID_LENGTH = 100;

    private final YCloudWebhookEventRepository eventRepository;
    private final BusinessRepository businessRepository;
    private final ConversationMessageRepository messageRepository;
    private final ConversationMessageService conversationMessageService;
    private final OutboundSendGuard sendGuard;
    private final TransactionTemplate transaction;

    public YCloudEchoProcessor(YCloudWebhookEventRepository eventRepository,
                               BusinessRepository businessRepository,
                               ConversationMessageRepository messageRepository,
                               ConversationMessageService conversationMessageService,
                               OutboundSendGuard sendGuard,
                               PlatformTransactionManager transactionManager) {
        this.eventRepository = eventRepository;
        this.businessRepository = businessRepository;
        this.messageRepository = messageRepository;
        this.conversationMessageService = conversationMessageService;
        this.sendGuard = sendGuard;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    static boolean isEcho(String eventType) {
        return EVENT_TYPES.contains(eventType);
    }

    /** Resuelve los ecos que estén esperando en una conversación, sin aguardar a su próximo intento. */
    void processPending(Long businessId, String customerPhone) {
        eventRepository.findIdsByConversation(YCloudEventStatus.PENDING, businessId, customerPhone, EVENT_TYPES)
                .forEach(this::process);
    }

    void process(Long eventId) {
        try {
            transaction.executeWithoutResult(status -> eventRepository.findByIdForUpdate(eventId)
                    .filter(event -> event.getProcessingStatus() == YCloudEventStatus.PENDING)
                    .ifPresent(this::handle));
        } catch (RuntimeException ex) {
            String cause = ex.getClass().getSimpleName();
            log.error("Falló el procesamiento de un eco de YCloud. id={}, causa={}", eventId, cause);
            transaction.executeWithoutResult(status -> eventRepository.findByIdForUpdate(eventId)
                    .filter(event -> event.getProcessingStatus() == YCloudEventStatus.PENDING)
                    .ifPresent(event -> YCloudEventProcessor.scheduleRetry(event, cause)));
        }
    }

    private void handle(YCloudWebhookEvent event) {
        Optional<Business> business = businessRepository.findByIdAndActiveTrue(event.getBusinessId())
                .filter(found -> found.getWhatsappProvider() == WhatsAppProvider.YCLOUD);
        if (business.isEmpty()) {
            finish(event, YCloudEventStatus.IGNORED, "El negocio ya no está activo o no usa YCloud");
            return;
        }
        String phone = PhoneNumbers.normalize(event.getCustomerPhone(), business.get().getTimezone());

        // Antes de mirar el historial: si no hay envío en curso, lo que AVNEX mandó ya está guardado.
        if (sendGuard.isSending(event.getBusinessId(), phone)) {
            event.setNextAttemptAt(Instant.now().plus(SEND_IN_PROGRESS_DELAY));
            return;
        }

        List<String> ids = new ArrayList<>();
        if (event.getWamid() != null && event.getWamid().length() <= MAX_HISTORY_ID_LENGTH) {
            ids.add(event.getWamid());
        }
        if (event.getProviderMessageId() != null) {
            ids.add(WhatsAppSender.YCLOUD_ID_PREFIX + event.getProviderMessageId());
        }
        if (ids.isEmpty()) {
            finish(event, YCloudEventStatus.IGNORED, "Sin un identificador utilizable");
            return;
        }
        for (String id : ids) {
            Optional<ConversationMessage> existing = messageRepository.findByExternalMessageId(id);
            if (existing.isPresent()) {
                boolean ours = existing.get().getBusinessId().equals(event.getBusinessId())
                        && existing.get().getDirection() == MessageDirection.OUTBOUND;
                if (ours) {
                    finish(event, YCloudEventStatus.PROCESSED, "El mensaje ya estaba en el historial");
                } else {
                    event.setProcessingStatus(YCloudEventStatus.FAILED);
                    event.setDetail("El id del mensaje ya pertenece a otro negocio o a un mensaje entrante");
                }
                return;
            }
        }

        Instant sentAt = event.getSendTime() != null ? event.getSendTime() : Instant.now();
        boolean takenOver = conversationMessageService.recordFromBusinessApp(
                event.getBusinessId(), phone, ids.get(0), event.getContent(), sentAt);
        finish(event, YCloudEventStatus.PROCESSED,
                takenOver ? "Intervención humana" : "Anterior a la reactivación del bot; no cambia el modo");
        log.info("Mensaje enviado desde WhatsApp Business registrado. businessId={}, pasaAHumano={}",
                event.getBusinessId(), takenOver);
    }

    private static void finish(YCloudWebhookEvent event, YCloudEventStatus status, String detail) {
        event.setProcessingStatus(status);
        event.setDetail(detail);
        event.setProcessedAt(Instant.now());
        event.setCustomerPhone(null);
        event.setContent(null);
    }

}
