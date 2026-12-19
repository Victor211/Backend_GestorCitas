package com.victor.appointmentmanager.api.modules.whatsapp.controller;

import com.victor.appointmentmanager.api.modules.ai.client.AiProvider;
import com.victor.appointmentmanager.api.modules.ai.service.ConversationService;
import com.victor.appointmentmanager.api.modules.conversations.entity.Conversation;
import com.victor.appointmentmanager.api.modules.conversations.entity.ConversationMessage;
import com.victor.appointmentmanager.api.modules.conversations.enums.ConversationMode;
import com.victor.appointmentmanager.api.modules.conversations.enums.MessageDirection;
import com.victor.appointmentmanager.api.modules.conversations.enums.MessageSenderType;
import com.victor.appointmentmanager.api.modules.conversations.enums.MessageType;
import com.victor.appointmentmanager.api.modules.conversations.repository.ConversationMessageRepository;
import com.victor.appointmentmanager.api.modules.conversations.repository.ConversationRepository;
import com.victor.appointmentmanager.api.modules.conversations.service.ConversationMessageService;
import com.victor.appointmentmanager.api.modules.customers.repository.CustomerRepository;
import com.victor.appointmentmanager.api.modules.whatsapp.client.WhatsAppClient;
import com.victor.appointmentmanager.api.modules.whatsapp.client.YCloudClient;
import com.victor.appointmentmanager.api.modules.whatsapp.entity.YCloudWebhookEvent;
import com.victor.appointmentmanager.api.modules.whatsapp.enums.YCloudEventStatus;
import com.victor.appointmentmanager.api.modules.whatsapp.repository.WhatsAppInboundEventRepository;
import com.victor.appointmentmanager.api.modules.whatsapp.repository.YCloudWebhookEventRepository;
import com.victor.appointmentmanager.api.modules.whatsapp.service.impl.YCloudEventProcessor;
import com.victor.appointmentmanager.api.shared.entity.Business;
import com.victor.appointmentmanager.api.shared.enums.WhatsAppProvider;
import com.victor.appointmentmanager.api.shared.repository.BusinessRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Webhook de YCloud contra el contexto real. El hilo de fondo está apagado: cada prueba decide cuándo
 * se procesa la cola, llamando a {@code processor.processDue()}. Sin {@code @Transactional}, porque lo
 * que se prueba depende de qué quedó confirmado en la base.
 */
@SpringBootTest
@AutoConfigureMockMvc
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.ANY)
@ExtendWith(OutputCaptureExtension.class)
@TestPropertySource(properties = {
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "app.jwt.secret=test-only-dummy-secret-never-used-in-production-0123456789",
        "app.jwt.expiration=3600000",
        "app.openai.api-key=test-key",
        "app.whatsapp.access-token=test-access-token",
        "app.whatsapp.verify-token=test-verify-token",
        "app.whatsapp.app-secret=test-app-secret",
        "app.whatsapp.graph-api-version=v21.0",
        "app.whatsapp.base-url=https://graph.example.com",
        "app.ycloud.webhook-secret=" + YCloudWebhookIntegrationTest.SECRET,
        "app.ycloud.webhook-worker-enabled=false"
})
class YCloudWebhookIntegrationTest {

    static final String SECRET = "whsec_dummy_for_tests";

    private static final String BUSINESS_PHONE = "+595982000000";
    private static final String OTHER_BUSINESS_PHONE = "+595982111111";
    private static final String CUSTOMER_E164 = "+595981000000";
    private static final String CUSTOMER_STORED = "595981000000";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private BusinessRepository businessRepository;
    @Autowired
    private YCloudWebhookEventRepository eventRepository;
    @Autowired
    private YCloudEventProcessor processor;
    @Autowired
    private ConversationRepository conversationRepository;
    @Autowired
    private ConversationMessageRepository messageRepository;
    @Autowired
    private CustomerRepository customerRepository;
    @Autowired
    private WhatsAppInboundEventRepository metaEventRepository;
    @MockitoSpyBean
    private ConversationMessageService conversationMessageService;

    @MockitoBean
    private AiProvider aiProvider;
    @MockitoBean
    private ConversationService conversationService;
    @MockitoBean
    private WhatsAppClient metaClient;
    @MockitoBean
    private YCloudClient yCloudClient;

    private Business business;

    @BeforeEach
    void setUp() {
        eventRepository.deleteAll();
        messageRepository.deleteAll();
        conversationRepository.deleteAll();
        jdbcTemplate.update("delete from businesses");
        business = yCloudBusiness(BUSINESS_PHONE);
    }

    private Business yCloudBusiness(String senderPhone) {
        Business created = new Business();
        created.setName("Negocio YCloud");
        created.setTimezone("America/Asuncion");
        created.setActive(true);
        created.setWhatsappProvider(WhatsAppProvider.YCLOUD);
        created.setWhatsappSenderPhone(senderPhone);
        return businessRepository.save(created);
    }

    private static String inbound(String eventId, String messageId, String wamid, String from, String to, String text) {
        return """
                {"id":"%s","type":"whatsapp.inbound_message.received","apiVersion":"v2",
                 "createTime":"2026-12-16T15:30:00Z","campoFuturo":{"x":1},
                 "whatsappInboundMessage":{"id":"%s","wamid":"%s","wabaId":"waba","from":"%s","to":"%s",
                   "customerProfile":{"name":"Cliente de prueba","otro":true},
                   "type":"text","text":{"body":"%s"}}}""".formatted(eventId, messageId, wamid, from, to, text);
    }

    private static String inbound(String text) {
        String unique = UUID.randomUUID().toString();
        return inbound("evt_" + unique, "yc_" + unique, "wamid." + unique, CUSTOMER_E164, BUSINESS_PHONE, text);
    }

    private static String statusUpdate(String eventId, String status, String errorCode) {
        return """
                {"id":"%s","type":"whatsapp.message.updated","apiVersion":"v2",
                 "whatsappMessage":{"id":"yc_out","wamid":"wamid.out","from":"%s","to":"%s",
                   "status":"%s","errorCode":"%s","errorMessage":"texto libre con datos"}}"""
                .formatted(eventId, BUSINESS_PHONE, CUSTOMER_E164, status, errorCode);
    }

    private static String signatureOf(String body) throws Exception {
        long timestamp = Instant.now().getEpochSecond();
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] hash = mac.doFinal((timestamp + "." + body).getBytes(StandardCharsets.UTF_8));
        return "t=" + timestamp + ",s=" + HexFormat.of().formatHex(hash);
    }

    private int send(String body) throws Exception {
        return send(body, signatureOf(body));
    }

    private int send(String body, String signature) throws Exception {
        var request = post("/api/webhooks/ycloud").contentType(MediaType.APPLICATION_JSON)
                .content(body.getBytes(StandardCharsets.UTF_8));
        if (signature != null) {
            request.header("YCloud-Signature", signature);
        }
        return mockMvc.perform(request).andReturn().getResponse().getStatus();
    }

    // Seguridad

    @Test
    void acceptsASignedRequestWithoutJwt() throws Exception {
        assertThat(send(inbound("Hola"))).isEqualTo(200);
    }

    @Test
    void rejectsARequestWithoutSignatureAndStoresNothing() throws Exception {
        assertThat(send(inbound("Hola"), null)).isEqualTo(403);
        assertThat(eventRepository.count()).isZero();
    }

    @Test
    void rejectsAnInvalidSignatureAndStoresNothing() throws Exception {
        assertThat(send(inbound("Hola"), signatureOf("otro cuerpo"))).isEqualTo(403);
        assertThat(eventRepository.count()).isZero();
    }

    @Test
    void onlyPostIsPublic() throws Exception {
        assertThat(mockMvc.perform(get("/api/webhooks/ycloud")).andReturn().getResponse().getStatus())
                .isEqualTo(401);
    }

    // Admisión y procesamiento

    @Test
    void theEventIsStoredBeforeRespondingAndProcessedAfterwards() throws Exception {
        assertThat(send(inbound("Hola, quiero reservar una cita"))).isEqualTo(200);

        assertThat(eventRepository.findAll()).singleElement()
                .satisfies(event -> assertThat(event.getProcessingStatus()).isEqualTo(YCloudEventStatus.PENDING));
        assertThat(messageRepository.count()).isZero();

        processor.processDue();

        assertThat(eventRepository.findAll()).singleElement().satisfies(event -> {
            assertThat(event.getProcessingStatus()).isEqualTo(YCloudEventStatus.PROCESSED);
            assertThat(event.getContent()).isNull();
            assertThat(event.getCustomerPhone()).isNull();
        });
        assertThat(messageRepository.findAll()).singleElement().satisfies(message -> {
            assertThat(message.getBusinessId()).isEqualTo(business.getId());
            assertThat(message.getDirection()).isEqualTo(MessageDirection.INBOUND);
            assertThat(message.getSenderType()).isEqualTo(MessageSenderType.CUSTOMER);
            assertThat(message.getMessageType()).isEqualTo(MessageType.TEXT);
            assertThat(message.getContent()).isEqualTo("Hola, quiero reservar una cita");
            assertThat(message.getExternalMessageId()).startsWith("wamid.");
        });
    }

    @Test
    void createsTheConversationWithTheInternalPhoneFormatAndNoCustomer() throws Exception {
        long customersBefore = customerRepository.count();
        send(inbound("Hola"));
        processor.processDue();

        assertThat(conversationRepository.findAll()).singleElement().satisfies(conversation -> {
            assertThat(conversation.getSenderPhone()).isEqualTo(CUSTOMER_STORED);
            assertThat(conversation.getUnreadCount()).isEqualTo(1);
            assertThat(conversation.getLastMessagePreview()).isEqualTo("Hola");
        });
        assertThat(customerRepository.count()).isEqualTo(customersBefore);
    }

    @Test
    void updatesTheExistingConversationAndReactivatesItIfArchived() throws Exception {
        Conversation existing = new Conversation();
        existing.setBusinessId(business.getId());
        existing.setSenderPhone(CUSTOMER_STORED);
        existing.setStartedAt(Instant.now());
        existing.setUnreadCount(2);
        existing.setArchivedAt(Instant.now());
        Long id = conversationRepository.save(existing).getId();

        send(inbound("Volví"));
        processor.processDue();

        assertThat(conversationRepository.findAll()).singleElement().satisfies(conversation -> {
            assertThat(conversation.getId()).isEqualTo(id);
            assertThat(conversation.getUnreadCount()).isEqualTo(3);
            assertThat(conversation.getArchivedAt()).isNull();
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"+595981000000", "595981000000", "+595 981 000-000"})
    void differentWaysOfWritingThePhoneShareOneConversation(String from) throws Exception {
        send(inbound("Primero"));
        send(inbound("evt_2", "yc_2", "wamid.2", from, BUSINESS_PHONE, "Segundo"));
        processor.processDue();

        assertThat(conversationRepository.count()).isEqualTo(1);
        assertThat(messageRepository.count()).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void neverCallsOpenAiNorSendsAnythingInEitherMode(boolean human) throws Exception {
        if (human) {
            Conversation conversation = new Conversation();
            conversation.setBusinessId(business.getId());
            conversation.setSenderPhone(CUSTOMER_STORED);
            conversation.setStartedAt(Instant.now());
            conversation.setMode(ConversationMode.HUMAN);
            conversationRepository.save(conversation);
        }

        send(inbound("Quiero un turno mañana a las 10"));
        processor.processDue();

        assertThat(messageRepository.count()).isEqualTo(1);
        verifyNoInteractions(aiProvider, conversationService, metaClient, yCloudClient);
    }

    // Identificación del negocio

    @Test
    void eachMessageGoesToTheBusinessThatOwnsTheDestinationNumber() throws Exception {
        Business other = yCloudBusiness(OTHER_BUSINESS_PHONE);

        send(inbound("evt_a", "yc_a", "wamid.a", CUSTOMER_E164, BUSINESS_PHONE, "Para el primero"));
        send(inbound("evt_b", "yc_b", "wamid.b", CUSTOMER_E164, OTHER_BUSINESS_PHONE, "Para el segundo"));
        processor.processDue();

        assertThat(messageRepository.findAll())
                .extracting(ConversationMessage::getBusinessId, ConversationMessage::getContent)
                .containsExactlyInAnyOrder(
                        org.assertj.core.groups.Tuple.tuple(business.getId(), "Para el primero"),
                        org.assertj.core.groups.Tuple.tuple(other.getId(), "Para el segundo"));
        assertThat(conversationRepository.count()).isEqualTo(2);
    }

    @Test
    void ignoresAMetaBusinessEvenIfItHasThatSenderPhone() throws Exception {
        business.setWhatsappProvider(WhatsAppProvider.META);
        businessRepository.save(business);

        assertThat(send(inbound("Hola"))).isEqualTo(200);
        assertThat(eventRepository.count()).isZero();
    }

    @Test
    void ignoresAnUnknownDestinationNumber() throws Exception {
        assertThat(send(inbound("e", "m", "w", CUSTOMER_E164, "+595982999999", "Hola"))).isEqualTo(200);
        assertThat(eventRepository.count()).isZero();
    }

    @Test
    void ignoresAnInactiveBusiness() throws Exception {
        business.setActive(false);
        businessRepository.save(business);

        assertThat(send(inbound("Hola"))).isEqualTo(200);
        assertThat(eventRepository.count()).isZero();
    }

    @Test
    void anEventWhoseBusinessLeftYCloudBeforeProcessingIsNotStoredInTheHistory() throws Exception {
        send(inbound("Hola"));
        business.setWhatsappProvider(WhatsAppProvider.META);
        businessRepository.save(business);

        processor.processDue();

        assertThat(messageRepository.count()).isZero();
        assertThat(eventRepository.findAll()).singleElement()
                .satisfies(event -> assertThat(event.getProcessingStatus()).isEqualTo(YCloudEventStatus.IGNORED));
    }

    // Duplicados

    @Test
    void theSameDeliveryTwiceIsStoredOnce() throws Exception {
        String body = inbound("Hola");

        assertThat(send(body)).isEqualTo(200);
        assertThat(send(body)).isEqualTo(200);
        processor.processDue();
        assertThat(send(body)).isEqualTo(200);
        processor.processDue();

        assertThat(eventRepository.count()).isEqualTo(1);
        assertThat(messageRepository.count()).isEqualTo(1);
    }

    @Test
    void theSameEventIdIsADuplicate() throws Exception {
        send(inbound("evt_same", "yc_1", "wamid.1", CUSTOMER_E164, BUSINESS_PHONE, "Hola"));
        send(inbound("evt_same", "yc_2", "wamid.2", CUSTOMER_E164, BUSINESS_PHONE, "Hola"));

        assertThat(eventRepository.count()).isEqualTo(1);
    }

    @Test
    void theSameWamidInAnotherEventIsADuplicate() throws Exception {
        send(inbound("evt_1", "yc_1", "wamid.same", CUSTOMER_E164, BUSINESS_PHONE, "Hola"));
        send(inbound("evt_2", "yc_2", "wamid.same", CUSTOMER_E164, BUSINESS_PHONE, "Hola"));

        assertThat(eventRepository.count()).isEqualTo(1);
    }

    @Test
    void theSameYCloudMessageIdInAnotherEventIsADuplicate() throws Exception {
        send(inbound("evt_1", "yc_same", "", CUSTOMER_E164, BUSINESS_PHONE, "Hola"));
        send(inbound("evt_2", "yc_same", "wamid.late", CUSTOMER_E164, BUSINESS_PHONE, "Hola"));

        assertThat(eventRepository.count()).isEqualTo(1);
    }

    @Test
    void withoutWamidTheHistoryUsesThePrefixedYCloudId() throws Exception {
        send(inbound("evt_1", "yc_only", "", CUSTOMER_E164, BUSINESS_PHONE, "Hola"));
        processor.processDue();

        assertThat(messageRepository.findByExternalMessageId("ycloud:yc_only")).isPresent();
    }

    @Test
    void concurrentIdenticalDeliveriesStoreOneEventAndOneMessage() throws Exception {
        String body = inbound("Hola");
        int requests = 8;
        ExecutorService pool = Executors.newFixedThreadPool(requests);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Integer>> responses = new ArrayList<>();
            for (int i = 0; i < requests; i++) {
                responses.add(pool.submit(() -> {
                    start.await();
                    return send(body);
                }));
            }
            start.countDown();
            for (Future<Integer> response : responses) {
                assertThat(response.get(30, TimeUnit.SECONDS)).isEqualTo(200);
            }
        } finally {
            pool.shutdownNow();
        }

        processor.processDue();

        assertThat(eventRepository.count()).isEqualTo(1);
        assertThat(messageRepository.count()).isEqualTo(1);
    }

    @Test
    void anIdAlreadyUsedByAnotherBusinessIsNotMixedIn() throws Exception {
        Business other = yCloudBusiness(OTHER_BUSINESS_PHONE);
        send(inbound("evt_a", "yc_a", "wamid.clash", CUSTOMER_E164, BUSINESS_PHONE, "Del primero"));
        processor.processDue();
        send(inbound("evt_b", "yc_b", "wamid.clash", CUSTOMER_E164, OTHER_BUSINESS_PHONE, "Del segundo"));
        processor.processDue();

        assertThat(messageRepository.findAll()).singleElement()
                .satisfies(message -> assertThat(message.getBusinessId()).isEqualTo(business.getId()));
        assertThat(eventRepository.findByEventId("evt_b")).get().satisfies(event -> {
            assertThat(event.getBusinessId()).isEqualTo(other.getId());
            assertThat(event.getProcessingStatus()).isEqualTo(YCloudEventStatus.FAILED);
        });
    }

    // Otros eventos

    @ParameterizedTest
    @ValueSource(strings = {"sent", "delivered", "read", "failed"})
    void recordsDeliveryStatusesWithoutTouchingTheHistory(String status) throws Exception {
        assertThat(send(statusUpdate("evt_" + status, status, "131026"))).isEqualTo(200);

        assertThat(eventRepository.findAll()).singleElement().satisfies(event -> {
            assertThat(event.getProcessingStatus()).isEqualTo(YCloudEventStatus.PROCESSED);
            assertThat(event.getDetail()).contains("status=" + status, "errorCode=131026", "wamid=wamid.out")
                    .doesNotContain("texto libre", "595981000000");
        });
        assertThat(messageRepository.count()).isZero();
        verifyNoInteractions(aiProvider, conversationService, metaClient, yCloudClient);
    }

    @Test
    void severalStatusesOfTheSameMessageAreAllRecorded() throws Exception {
        send(statusUpdate("evt_1", "sent", ""));
        send(statusUpdate("evt_2", "delivered", ""));
        send(statusUpdate("evt_2", "delivered", ""));

        assertThat(eventRepository.count()).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"whatsapp.smb.message.echoes", "whatsapp.smb.history", "contact.created", "algo.nuevo"})
    void echoesHistoryAndUnknownEventsAreAcknowledgedWithoutEffects(String type) throws Exception {
        String body = """
                {"id":"evt_x","type":"%s","whatsappMessage":{"id":"m","wamid":"w","from":"%s","to":"%s",
                 "type":"text","text":{"body":"respondido desde el celular"}}}"""
                .formatted(type, BUSINESS_PHONE, CUSTOMER_E164);

        assertThat(send(body)).isEqualTo(200);

        processor.processDue();
        assertThat(eventRepository.count()).isZero();
        assertThat(messageRepository.count()).isZero();
        assertThat(conversationRepository.count()).isZero();
        verifyNoInteractions(aiProvider, conversationService, metaClient, yCloudClient);
    }

    @ParameterizedTest
    @ValueSource(strings = {"image", "audio", "location", "reaction", "unsupported"})
    void nonTextMessagesAreAcknowledgedAndNotStored(String type) throws Exception {
        String body = """
                {"id":"evt_x","type":"whatsapp.inbound_message.received",
                 "whatsappInboundMessage":{"id":"m","wamid":"w","from":"%s","to":"%s","type":"%s"}}"""
                .formatted(CUSTOMER_E164, BUSINESS_PHONE, type);

        assertThat(send(body)).isEqualTo(200);
        assertThat(eventRepository.count()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "esto no es json",
            "null",
            "{}",
            "{\"id\":\"evt_1\"}",
            "{\"type\":\"whatsapp.inbound_message.received\"}",
            "{\"id\":\"evt_1\",\"type\":\"whatsapp.inbound_message.received\"}",
            "{\"id\":\"evt_1\",\"type\":\"whatsapp.inbound_message.received\",\"whatsappInboundMessage\":{\"type\":\"text\"}}",
            "{\"id\":\"evt_1\",\"type\":\"whatsapp.inbound_message.received\",\"whatsappInboundMessage\":{\"id\":\"m\",\"to\":\"+595982000000\",\"type\":\"text\"}}",
            "{\"id\":\"evt_1\",\"type\":\"whatsapp.message.updated\"}"
    })
    void invalidEventsAreRejectedAndNotStored(String body) throws Exception {
        assertThat(send(body)).isEqualTo(400);
        assertThat(eventRepository.count()).isZero();
    }

    // Durabilidad y recuperación

    @Test
    void doesNotAnswer200IfTheEventCouldNotBeStored() throws Exception {
        jdbcTemplate.execute("alter table ycloud_webhook_events add constraint tmp_block check (event_id <> 'evt_blocked')");
        try {
            String body = inbound("evt_blocked", "yc_1", "wamid.1", CUSTOMER_E164, BUSINESS_PHONE, "Hola");
            int status;
            try {
                status = send(body);
            } catch (Exception propagated) {
                status = 500;
            }
            assertThat(status).isGreaterThanOrEqualTo(400);
            assertThat(eventRepository.count()).isZero();
        } finally {
            jdbcTemplate.execute("alter table ycloud_webhook_events drop constraint tmp_block");
        }
    }

    @Test
    void anEventLeftPendingBeforeARestartIsProcessedLater() {
        YCloudWebhookEvent leftBehind = new YCloudWebhookEvent();
        leftBehind.setEventId("evt_before_restart");
        leftBehind.setEventType("whatsapp.inbound_message.received");
        leftBehind.setBusinessId(business.getId());
        leftBehind.setWamid("wamid.before");
        leftBehind.setCustomerPhone(CUSTOMER_E164);
        leftBehind.setContent("Llegó antes del reinicio");
        leftBehind.setProcessingStatus(YCloudEventStatus.PENDING);
        leftBehind.setNextAttemptAt(Instant.now().minusSeconds(60));
        eventRepository.save(leftBehind);

        processor.processDue();

        assertThat(messageRepository.findByExternalMessageId("wamid.before")).isPresent();
    }

    @Test
    void aFailureWhileProcessingRollsBackAndSchedulesARetry(CapturedOutput output) throws Exception {
        send(inbound("contenido-privado"));
        doAnswer(invocation -> {
            invocation.callRealMethod();
            throw new IllegalStateException("se cayó con contenido-privado");
        }).when(conversationMessageService).recordInbound(anyLong(), any(), any(), any());

        processor.processDue();

        assertThat(messageRepository.count()).isZero();
        assertThat(conversationRepository.count()).isZero();
        YCloudWebhookEvent event = eventRepository.findAll().get(0);
        assertThat(event.getProcessingStatus()).isEqualTo(YCloudEventStatus.PENDING);
        assertThat(event.getAttempts()).isEqualTo(1);
        assertThat(event.getNextAttemptAt()).isAfter(Instant.now());
        assertThat(event.getDetail()).isEqualTo("IllegalStateException");
        assertThat(output).doesNotContain("contenido-privado");

        // Todavía no le toca.
        processor.processDue();
        assertThat(eventRepository.findAll().get(0).getAttempts()).isEqualTo(1);

        org.mockito.Mockito.reset(conversationMessageService);
        makeDue();
        processor.processDue();

        assertThat(messageRepository.count()).isEqualTo(1);
        assertThat(eventRepository.findAll().get(0).getProcessingStatus()).isEqualTo(YCloudEventStatus.PROCESSED);
    }

    @Test
    void afterFiveFailuresTheEventIsMarkedFailedAndKeepsItsContent() throws Exception {
        send(inbound("Hola"));
        doThrow(new IllegalStateException()).when(conversationMessageService)
                .recordInbound(anyLong(), any(), any(), any());

        for (int i = 0; i < 5; i++) {
            makeDue();
            processor.processDue();
        }

        YCloudWebhookEvent event = eventRepository.findAll().get(0);
        assertThat(event.getProcessingStatus()).isEqualTo(YCloudEventStatus.FAILED);
        assertThat(event.getAttempts()).isEqualTo(5);
        assertThat(event.getContent()).isEqualTo("Hola");
    }

    private void makeDue() {
        jdbcTemplate.update("update ycloud_webhook_events set next_attempt_at = dateadd('MINUTE', -1, current_timestamp)");
    }

    // Convivencia con Meta

    @Test
    void theMetaWebhookKeepsItsOwnSecurityAndTables() throws Exception {
        String body = inbound("Hola");
        int status = mockMvc.perform(post("/api/webhooks/whatsapp").contentType(MediaType.APPLICATION_JSON)
                        .header("YCloud-Signature", signatureOf(body)).content(body))
                .andReturn().getResponse().getStatus();

        assertThat(status).isEqualTo(403);

        long metaEventsBefore = metaEventRepository.count();
        send(body);
        processor.processDue();
        assertThat(metaEventRepository.count()).isEqualTo(metaEventsBefore);
    }

}
