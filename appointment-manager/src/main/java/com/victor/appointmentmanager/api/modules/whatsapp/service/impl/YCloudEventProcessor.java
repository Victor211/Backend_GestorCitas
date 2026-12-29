package com.victor.appointmentmanager.api.modules.whatsapp.service.impl;

import com.victor.appointmentmanager.api.common.util.PhoneNumbers;
import com.victor.appointmentmanager.api.modules.ai.dto.response.ConversationResponse;
import com.victor.appointmentmanager.api.modules.ai.entity.ConversationState;
import com.victor.appointmentmanager.api.modules.ai.service.ConversationService;
import com.victor.appointmentmanager.api.modules.ai.service.impl.ConversationStateStore;
import com.victor.appointmentmanager.api.modules.conversations.entity.Conversation;
import com.victor.appointmentmanager.api.modules.conversations.entity.ConversationMessage;
import com.victor.appointmentmanager.api.modules.conversations.enums.ConversationMode;
import com.victor.appointmentmanager.api.modules.conversations.enums.MessageDirection;
import com.victor.appointmentmanager.api.modules.conversations.repository.ConversationMessageRepository;
import com.victor.appointmentmanager.api.modules.conversations.repository.ConversationRepository;
import com.victor.appointmentmanager.api.modules.conversations.service.ConversationMessageService;
import com.victor.appointmentmanager.api.modules.whatsapp.client.OutboundSendGuard;
import com.victor.appointmentmanager.api.modules.whatsapp.client.WhatsAppSender;
import com.victor.appointmentmanager.api.modules.whatsapp.config.YCloudProperties;
import com.victor.appointmentmanager.api.modules.whatsapp.entity.YCloudWebhookEvent;
import com.victor.appointmentmanager.api.modules.whatsapp.enums.YCloudEventStatus;
import com.victor.appointmentmanager.api.modules.whatsapp.enums.YCloudReplyState;
import com.victor.appointmentmanager.api.modules.whatsapp.exception.WhatsAppApiException;
import com.victor.appointmentmanager.api.modules.whatsapp.repository.YCloudDueEvent;
import com.victor.appointmentmanager.api.modules.whatsapp.repository.YCloudWebhookEventRepository;
import com.victor.appointmentmanager.api.shared.entity.Business;
import com.victor.appointmentmanager.api.shared.enums.WhatsAppProvider;
import com.victor.appointmentmanager.api.shared.repository.BusinessRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.orm.jpa.EntityManagerHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Procesa los eventos pendientes de YCloud: guarda el mensaje entrante, pide la respuesta a la misma
 * lógica conversacional que usa Meta y la envía.
 *
 * <p>Ni el bot ni el envío se pueden deshacer, así que cada paso se confirma en la base <em>antes</em>
 * de empezar (ver {@link YCloudReplyState}) y ninguno de los dos se repite. Las llamadas externas
 * quedan siempre fuera de las transacciones.
 *
 * <p>Quien llama debe asegurar que dos mensajes de una misma conversación no se procesen a la vez
 * (ver {@link YCloudEventWorker}).
 */
@Service
@Slf4j
public class YCloudEventProcessor {

    static final int MAX_ATTEMPTS = 5;

    /**
     * Tiempo que un paso iniciado se considera en curso. Pasado ese plazo sin resultado, se asume
     * interrumpido (reinicio o caída) y el evento queda para revisión.
     */
    static final Duration STEP_LEASE = Duration.ofMinutes(5);

    private static final int BATCH_SIZE = 500;
    private static final int MAX_HISTORY_ID_LENGTH = 100;
    private static final Duration RETRY_STEP = Duration.ofSeconds(30);
    private static final String BUSINESS_UNAVAILABLE = "El negocio ya no está activo o no usa YCloud";

    private final YCloudWebhookEventRepository eventRepository;
    private final BusinessRepository businessRepository;
    private final ConversationRepository conversationRepository;
    private final ConversationMessageRepository messageRepository;
    private final ConversationMessageService conversationMessageService;
    private final ConversationService conversationService;
    private final WhatsAppSender whatsAppSender;
    private final OutboundSendGuard sendGuard;
    private final YCloudEchoProcessor echoProcessor;
    private final ConversationStateStore conversationStateStore;
    private final YCloudProperties properties;
    private final EntityManagerFactory entityManagerFactory;
    private final TransactionTemplate transaction;

    public YCloudEventProcessor(YCloudWebhookEventRepository eventRepository,
                                BusinessRepository businessRepository,
                                ConversationRepository conversationRepository,
                                ConversationMessageRepository messageRepository,
                                ConversationMessageService conversationMessageService,
                                ConversationService conversationService,
                                WhatsAppSender whatsAppSender,
                                OutboundSendGuard sendGuard,
                                YCloudEchoProcessor echoProcessor,
                                ConversationStateStore conversationStateStore,
                                YCloudProperties properties,
                                PlatformTransactionManager transactionManager,
                                EntityManagerFactory entityManagerFactory) {
        this.eventRepository = eventRepository;
        this.businessRepository = businessRepository;
        this.conversationRepository = conversationRepository;
        this.messageRepository = messageRepository;
        this.conversationMessageService = conversationMessageService;
        this.conversationService = conversationService;
        this.whatsAppSender = whatsAppSender;
        this.sendGuard = sendGuard;
        this.echoProcessor = echoProcessor;
        this.conversationStateStore = conversationStateStore;
        this.properties = properties;
        this.transaction = new TransactionTemplate(transactionManager);
        this.entityManagerFactory = entityManagerFactory;
    }

    /** Los eventos pendientes cuyo momento de intento ya llegó, en orden de llegada. */
    List<YCloudDueEvent> findDue() {
        return eventRepository.findDue(YCloudEventStatus.PENDING, Instant.now(), PageRequest.of(0, BATCH_SIZE));
    }

    /** Procesa en este hilo, de a uno, todo lo pendiente. */
    public void processDue() {
        findDue().forEach(due -> process(due.id()));
    }

    /** Datos de un paso que sigue fuera de la transacción: {@code text} es el mensaje o la respuesta. */
    private record Turn(Business business, String phone, String text) {
    }

    void process(Long eventId) {
        Optional<YCloudWebhookEvent> found = eventRepository.findById(eventId);
        if (found.isEmpty()) {
            return;
        }
        if (YCloudEchoProcessor.isEcho(found.get().getEventType())) {
            echoProcessor.process(eventId);
            return;
        }
        Long businessId = found.get().getBusinessId();
        String customerPhone = found.get().getCustomerPhone();
        try {
            if (!inTransaction(eventId, this::receive).orElse(false)) {
                return;
            }
            // Si ya llegó un aviso de que una persona respondió, se aplica antes de mirar el modo.
            echoProcessor.processPending(businessId, customerPhone);
            Optional<Turn> incoming = inTransaction(eventId, this::startGenerating);
            incoming.ifPresent(turn -> generate(eventId, turn));
            // Sin mensaje entrante que procesar, lo que haya para enviar es una respuesta anterior a un reinicio.
            echoProcessor.processPending(businessId, customerPhone);
            send(eventId, incoming.isEmpty());
            // Lo que haya llegado mientras se enviaba.
            echoProcessor.processPending(businessId, customerPhone);
        } catch (RuntimeException ex) {
            // Solo la clase de la excepción: su mensaje puede contener el texto o el teléfono del cliente.
            String cause = ex.getClass().getSimpleName();
            log.error("Falló el procesamiento de un evento de YCloud. id={}, causa={}", eventId, cause);
            // Solo se reintenta lo que todavía no llegó al bot; el resto lo resuelve el vencimiento del plazo.
            inTransaction(eventId, event -> {
                if (event.getReplyState() == null || event.getReplyState() == YCloudReplyState.WAITING) {
                    scheduleRetry(event, cause);
                }
                return true;
            });
        }
    }

    /** Ejecuta un paso con la fila bloqueada, solo si el evento sigue pendiente. */
    private <T> Optional<T> inTransaction(Long eventId, Function<YCloudWebhookEvent, T> step) {
        return Optional.ofNullable(transaction.execute(status -> eventRepository.findByIdForUpdate(eventId)
                .filter(event -> event.getProcessingStatus() == YCloudEventStatus.PENDING)
                .map(step)
                .orElse(null)));
    }

    /**
     * Guarda el mensaje en el historial y decide si el evento sigue adelante. También cierra los pasos
     * que quedaron interrumpidos.
     *
     * @return {@code true} si hay que generar o enviar una respuesta
     */
    private boolean receive(YCloudWebhookEvent event) {
        if (event.getNextAttemptAt().isAfter(Instant.now())) {
            return false;
        }
        if (event.getReplyState() == YCloudReplyState.GENERATING) {
            fail(event, YCloudReplyState.GENERATING,
                    "Se interrumpió mientras el bot procesaba; revisar citas y responder a mano");
            return false;
        }
        if (event.getReplyState() == YCloudReplyState.SENDING) {
            fail(event, YCloudReplyState.UNCERTAIN, "Se interrumpió durante el envío; no se reenvía");
            return false;
        }
        if (event.getReplyState() != null) {
            return true;
        }

        Optional<Business> business = activeYCloudBusiness(event);
        if (business.isEmpty()) {
            finish(event, YCloudEventStatus.IGNORED, YCloudReplyState.SKIPPED, BUSINESS_UNAVAILABLE);
            return false;
        }

        String historyId = historyIdOf(event);
        Optional<ConversationMessage> existing = messageRepository.findByExternalMessageId(historyId);
        if (existing.isPresent()) {
            boolean sameMessage = existing.get().getBusinessId().equals(event.getBusinessId())
                    && existing.get().getDirection() == MessageDirection.INBOUND;
            if (sameMessage) {
                finish(event, YCloudEventStatus.PROCESSED, YCloudReplyState.SKIPPED,
                        "El mensaje ya estaba en el historial");
            } else {
                fail(event, null, "El id del mensaje ya pertenece a otro negocio o a un mensaje saliente");
            }
            return false;
        }

        conversationMessageService.recordInbound(event.getBusinessId(), phoneOf(event, business.get()),
                historyId, event.getContent());
        event.setReplyState(YCloudReplyState.WAITING);
        return true;
    }

    /** Comprueba que todavía corresponda responder y deja constancia de que el bot va a ejecutarse. */
    private Turn startGenerating(YCloudWebhookEvent event) {
        if (event.getReplyState() != YCloudReplyState.WAITING) {
            return null;
        }
        Optional<Business> business = activeYCloudBusiness(event);
        String reason = business.isEmpty() ? BUSINESS_UNAVAILABLE : reasonNotToReply(event, business.get());
        if (reason != null) {
            finish(event, YCloudEventStatus.PROCESSED, YCloudReplyState.SKIPPED, reason);
            return null;
        }
        lease(event, YCloudReplyState.GENERATING);
        return new Turn(business.get(), phoneOf(event, business.get()), event.getContent());
    }

    private void generate(Long eventId, Turn turn) {
        Long businessId = turn.business().getId();
        String reply;
        String failure = null;
        try {
            ConversationResponse response = withPersistenceSession(() ->
                    conversationService.processChannelConversation(businessId, turn.phone(), turn.text()));
            reply = response == null ? null : response.getReply();
            if (response != null) {
                log.info("Intención detectada: {}", response.getIntent());
            }
        } catch (RuntimeException ex) {
            // Igual que en Meta, el cliente no se queda sin respuesta. El bot no se vuelve a ejecutar.
            failure = "Falló el bot: " + ex.getClass().getSimpleName();
            log.error("Falló el bot al procesar un mensaje de YCloud. id={}, businessId={}, causa={}",
                    eventId, businessId, ex.getClass().getSimpleName());
            reply = WhatsAppWebhookServiceImpl.PROCESSING_FAILURE_REPLY;
        }

        String replyText = reply;
        String detail = failure;
        inTransaction(eventId, event -> {
            if (replyText == null || replyText.isBlank()) {
                log.warn("ConversationService devolvió una respuesta vacía. businessId={}", businessId);
                finish(event, YCloudEventStatus.PROCESSED, YCloudReplyState.SKIPPED, "Respuesta vacía");
            } else {
                event.setReplyText(replyText);
                event.setDetail(detail);
                lease(event, YCloudReplyState.READY);
            }
            return true;
        });
    }

    /**
     * El bot recorre relaciones perezosas fuera de una transacción. Con Meta corre dentro de la petición
     * HTTP, donde Spring mantiene abierta la sesión de JPA ("open in view"); este hilo abre la suya.
     */
    private <T> T withPersistenceSession(Supplier<T> work) {
        if (TransactionSynchronizationManager.hasResource(entityManagerFactory)) {
            return work.get();
        }
        EntityManager entityManager = entityManagerFactory.createEntityManager();
        TransactionSynchronizationManager.bindResource(entityManagerFactory, new EntityManagerHolder(entityManager));
        try {
            return work.get();
        } finally {
            TransactionSynchronizationManager.unbindResource(entityManagerFactory);
            entityManager.close();
        }
    }

    private void send(Long eventId, boolean recovered) {
        AtomicReference<Turn> suppressed = new AtomicReference<>();
        Optional<Turn> outgoing = inTransaction(eventId, event -> startSending(event, recovered, suppressed));
        if (suppressed.get() != null) {
            discardDraft(suppressed.get());
        }
        if (outgoing.isEmpty()) {
            return;
        }
        Turn turn = outgoing.get();
        try (var sending = sendGuard.begin(turn.business().getId(), turn.phone())) {
            deliver(eventId, turn);
        }
    }

    /**
     * La respuesta no llegó al cliente, así que el borrador que la acompañaba no debe seguir vivo: un
     * "sí" posterior confirmaría algo que nunca vio. No deshace citas ya creadas.
     */
    private void discardDraft(Turn turn) {
        ConversationState state = conversationStateStore.loadOrCreate(turn.business().getId(), turn.phone());
        state.resetForNewConversation();
        conversationStateStore.save(state);
    }

    private void deliver(Long eventId, Turn turn) {
        Long businessId = turn.business().getId();
        String externalMessageId;
        try {
            externalMessageId = whatsAppSender.sendText(turn.business(), turn.phone(), turn.text());
        } catch (RuntimeException ex) {
            boolean notSent = ex instanceof WhatsAppApiException api && !api.isDeliveryUncertain();
            log.error("No se completó el envío por YCloud. id={}, businessId={}, resultado={}",
                    eventId, businessId, notSent ? "NO_ENVIADO" : "INCIERTO");
            inTransaction(eventId, event -> {
                fail(event, notSent ? YCloudReplyState.SEND_FAILED : YCloudReplyState.UNCERTAIN,
                        notSent ? "El envío falló y el mensaje no salió"
                                : "Envío de resultado incierto; no se reenvía");
                return true;
            });
            return;
        }

        inTransaction(eventId, event -> {
            if (event.getDetail() == null) {
                finish(event, YCloudEventStatus.PROCESSED, YCloudReplyState.SENT, null);
            } else {
                // Salió el aviso de cortesía, pero el mensaje del cliente quedó sin atender.
                fail(event, YCloudReplyState.SENT, event.getDetail());
            }
            return true;
        });
        try {
            conversationMessageService.recordOutbound(businessId, turn.phone(), externalMessageId, turn.text());
        } catch (RuntimeException ex) {
            log.error("No se pudo persistir el historial OUTBOUND. id={}, businessId={}, causa={}",
                    eventId, businessId, ex.getClass().getSimpleName());
        }
    }

    private Turn startSending(YCloudWebhookEvent event, boolean recovered, AtomicReference<Turn> suppressed) {
        if (event.getReplyState() != YCloudReplyState.READY) {
            return null;
        }
        Optional<Business> business = activeYCloudBusiness(event);
        if (business.isPresent()) {
            String intervention = humanIntervention(event, business.get());
            if (intervention != null) {
                suppressed.set(new Turn(business.get(), phoneOf(event, business.get()), null));
                String reply = event.getReplyText();
                finish(event, YCloudEventStatus.PROCESSED, YCloudReplyState.SKIPPED,
                        "Respuesta suprimida. " + intervention);
                // Se conserva para que se pueda revisar qué iba a decir (pudo confirmar una cita).
                event.setReplyText(reply);
                return null;
            }
        }
        String reason;
        if (business.isEmpty()) {
            reason = BUSINESS_UNAVAILABLE;
        } else if (!whatsAppSender.isConfigured(business.get())) {
            reason = "El negocio no tiene configurado el emisor de WhatsApp";
        } else {
            reason = recovered ? reasonNotToReply(event, business.get()) : null;
        }
        if (reason != null) {
            // La respuesta ya estaba generada (pudo confirmar una cita): que alguien la revise.
            fail(event, YCloudReplyState.SEND_FAILED, "Respuesta no enviada. " + reason);
            return null;
        }
        lease(event, YCloudReplyState.SENDING);
        return new Turn(business.get(), phoneOf(event, business.get()), event.getReplyText());
    }

    private String reasonNotToReply(YCloudWebhookEvent event, Business business) {
        if (event.getSendTime() == null) {
            return "Sin fecha de envío válida";
        }
        if (event.getSendTime().isBefore(Instant.now().minus(properties.getReplyMaxAge()))) {
            return "Mensaje antiguo";
        }
        return humanIntervention(event, business);
    }

    /** Si una persona atiende la conversación, o la atendió después de que llegó este mensaje. */
    private String humanIntervention(YCloudWebhookEvent event, Business business) {
        Optional<Conversation> conversation = conversationRepository
                .findByBusinessIdAndSenderPhone(business.getId(), phoneOf(event, business));
        if (conversation.map(Conversation::getMode).orElse(null) == ConversationMode.HUMAN) {
            return "Conversación en modo HUMAN";
        }
        boolean beforeRelease = event.getSendTime() != null && conversation.map(Conversation::getBotReleasedAt)
                .map(event.getSendTime()::isBefore)
                .orElse(false);
        return beforeRelease ? "Mensaje anterior a la reactivación del bot" : null;
    }

    private Optional<Business> activeYCloudBusiness(YCloudWebhookEvent event) {
        return businessRepository.findByIdAndActiveTrue(event.getBusinessId())
                .filter(found -> found.getWhatsappProvider() == WhatsAppProvider.YCLOUD);
    }

    /** El teléfono del cliente en el formato interno, el mismo que usa la conversación. */
    private static String phoneOf(YCloudWebhookEvent event, Business business) {
        return PhoneNumbers.normalize(event.getCustomerPhone(), business.getTimezone());
    }

    /** El wamid; si no vino o no entra en la columna del historial, el id de YCloud con su prefijo. */
    private static String historyIdOf(YCloudWebhookEvent event) {
        String wamid = event.getWamid();
        if (wamid != null && (wamid.length() <= MAX_HISTORY_ID_LENGTH || event.getProviderMessageId() == null)) {
            return wamid;
        }
        return WhatsAppSender.YCLOUD_ID_PREFIX + event.getProviderMessageId();
    }

    private static void lease(YCloudWebhookEvent event, YCloudReplyState state) {
        event.setReplyState(state);
        event.setNextAttemptAt(Instant.now().plus(STEP_LEASE));
    }

    private static void finish(YCloudWebhookEvent event, YCloudEventStatus status, YCloudReplyState replyState,
                               String detail) {
        event.setProcessingStatus(status);
        event.setReplyState(replyState);
        event.setDetail(detail);
        event.setProcessedAt(Instant.now());
        event.setCustomerPhone(null);
        event.setContent(null);
        event.setReplyText(null);
    }

    /** Requiere revisión manual: conserva teléfono, mensaje y respuesta. */
    private static void fail(YCloudWebhookEvent event, YCloudReplyState replyState, String detail) {
        event.setProcessingStatus(YCloudEventStatus.FAILED);
        event.setReplyState(replyState);
        event.setDetail(detail);
        event.setProcessedAt(Instant.now());
    }

    static void scheduleRetry(YCloudWebhookEvent event, String cause) {
        event.setAttempts(event.getAttempts() + 1);
        event.setDetail(cause);
        if (event.getAttempts() >= MAX_ATTEMPTS) {
            event.setProcessingStatus(YCloudEventStatus.FAILED);
        } else {
            event.setNextAttemptAt(Instant.now().plus(RETRY_STEP.multipliedBy(1L << (event.getAttempts() - 1))));
        }
    }

}
