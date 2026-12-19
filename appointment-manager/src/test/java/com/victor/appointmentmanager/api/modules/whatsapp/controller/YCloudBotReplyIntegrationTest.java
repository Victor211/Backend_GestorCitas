package com.victor.appointmentmanager.api.modules.whatsapp.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.victor.appointmentmanager.api.modules.ai.client.AiProvider;
import com.victor.appointmentmanager.api.modules.ai.dto.response.ConversationResponse;
import com.victor.appointmentmanager.api.modules.ai.enums.ConversationIntent;
import com.victor.appointmentmanager.api.modules.ai.service.ConversationService;
import com.victor.appointmentmanager.api.modules.auth.dto.request.RegisterRequest;
import com.victor.appointmentmanager.api.modules.conversations.entity.Conversation;
import com.victor.appointmentmanager.api.modules.conversations.entity.ConversationMessage;
import com.victor.appointmentmanager.api.modules.conversations.enums.ConversationMode;
import com.victor.appointmentmanager.api.modules.conversations.enums.MessageDirection;
import com.victor.appointmentmanager.api.modules.conversations.enums.MessageSenderType;
import com.victor.appointmentmanager.api.modules.conversations.repository.ConversationMessageRepository;
import com.victor.appointmentmanager.api.modules.conversations.repository.ConversationRepository;
import com.victor.appointmentmanager.api.modules.customers.dto.request.CreateCustomerRequest;
import com.victor.appointmentmanager.api.modules.employees.dto.request.CreateEmployeeRequest;
import com.victor.appointmentmanager.api.modules.schedule.dto.request.CreateScheduleRequest;
import com.victor.appointmentmanager.api.modules.services.dto.request.CreateServiceRequest;
import com.victor.appointmentmanager.api.modules.whatsapp.client.WhatsAppClient;
import com.victor.appointmentmanager.api.modules.whatsapp.client.YCloudClient;
import com.victor.appointmentmanager.api.modules.whatsapp.config.YCloudProperties;
import com.victor.appointmentmanager.api.modules.whatsapp.dto.ycloud.YCloudSendMessageResponse;
import com.victor.appointmentmanager.api.modules.whatsapp.entity.YCloudWebhookEvent;
import com.victor.appointmentmanager.api.modules.whatsapp.enums.YCloudEventStatus;
import com.victor.appointmentmanager.api.modules.whatsapp.enums.YCloudReplyState;
import com.victor.appointmentmanager.api.modules.whatsapp.exception.WhatsAppApiException;
import com.victor.appointmentmanager.api.modules.whatsapp.repository.YCloudWebhookEventRepository;
import com.victor.appointmentmanager.api.modules.whatsapp.service.impl.YCloudEventProcessor;
import com.victor.appointmentmanager.api.modules.whatsapp.service.impl.YCloudEventWorker;
import com.victor.appointmentmanager.api.shared.entity.Business;
import com.victor.appointmentmanager.api.shared.enums.WhatsAppProvider;
import com.victor.appointmentmanager.api.shared.repository.BusinessRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Respuesta automática del bot por YCloud. OpenAI y los dos proveedores de WhatsApp están simulados;
 * el resto (conversación, citas, historial y cola) es real.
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
        "app.ycloud.webhook-secret=" + YCloudBotReplyIntegrationTest.SECRET,
        "app.ycloud.webhook-worker-enabled=false"
})
class YCloudBotReplyIntegrationTest {

    static final String SECRET = "whsec_dummy_for_tests";

    private static final String REPLY = "¡Hola! ¿En qué puedo ayudarte?";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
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

    @MockitoSpyBean
    private ConversationService conversationService;
    @MockitoBean
    private AiProvider aiProvider;
    @MockitoBean
    private WhatsAppClient metaClient;
    @MockitoBean
    private YCloudClient yCloudClient;

    private Business business;
    private String businessPhone;
    private String customerPhone;
    private final AtomicInteger sent = new AtomicInteger();

    @BeforeEach
    void setUp() {
        eventRepository.deleteAll();
        messageRepository.deleteAll();
        conversationRepository.deleteAll();
        businessPhone = randomPhone();
        customerPhone = randomPhone();
        business = yCloudBusiness(businessPhone);
        when(yCloudClient.sendTextMessage(anyString(), anyString(), anyString())).thenAnswer(invocation -> {
            YCloudSendMessageResponse response = mock(YCloudSendMessageResponse.class);
            when(response.getWamid()).thenReturn("wamid.out." + UUID.randomUUID() + sent.incrementAndGet());
            return response;
        });
    }

    private static String randomPhone() {
        return "+59598" + ThreadLocalRandom.current().nextInt(1_000_000, 9_999_999);
    }

    private static String digits(String phone) {
        return phone.substring(1);
    }

    private Business yCloudBusiness(String senderPhone) {
        Business created = new Business();
        created.setName("Negocio YCloud " + senderPhone);
        created.setTimezone("America/Asuncion");
        created.setActive(true);
        created.setWhatsappProvider(WhatsAppProvider.YCLOUD);
        created.setWhatsappSenderPhone(senderPhone);
        return businessRepository.save(created);
    }

    private void botReplies(String reply) {
        doReturn(new ConversationResponse(reply, ConversationIntent.GREETING, 1.0, null))
                .when(conversationService).processChannelConversation(anyLong(), anyString(), anyString());
    }

    // Envío del webhook

    private String event(String id, String from, String to, String text, String sendTime) {
        String time = sendTime == null ? "" : ",\"sendTime\":\"" + sendTime + "\"";
        return """
                {"id":"evt_%s","type":"whatsapp.inbound_message.received",
                 "whatsappInboundMessage":{"id":"yc_%s","wamid":"wamid.%s","from":"%s","to":"%s",
                   "type":"text","text":{"body":"%s"}%s}}""".formatted(id, id, id, from, to, text, time);
    }

    private String event(String text) {
        return event(UUID.randomUUID().toString(), customerPhone, businessPhone, text, Instant.now().toString());
    }

    private void deliver(String body) throws Exception {
        long timestamp = Instant.now().getEpochSecond();
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String signature = HexFormat.of().formatHex(
                mac.doFinal((timestamp + "." + body).getBytes(StandardCharsets.UTF_8)));
        mockMvc.perform(post("/api/webhooks/ycloud").contentType(MediaType.APPLICATION_JSON)
                        .header("YCloud-Signature", "t=" + timestamp + ",s=" + signature)
                        .content(body.getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isOk());
    }

    private YCloudWebhookEvent onlyEvent() {
        List<YCloudWebhookEvent> events = eventRepository.findAll();
        assertThat(events).hasSize(1);
        return events.get(0);
    }

    private void assertOutcome(YCloudEventStatus processing, YCloudReplyState reply) {
        YCloudWebhookEvent event = onlyEvent();
        assertThat(event.getProcessingStatus()).isEqualTo(processing);
        assertThat(event.getReplyState()).isEqualTo(reply);
    }

    private List<ConversationMessage> history() {
        return messageRepository.findAll();
    }

    private void expireLease() {
        jdbcTemplate.update("update ycloud_webhook_events set next_attempt_at = dateadd('MINUTE', -1, current_timestamp)");
    }

    // Flujo normal

    @Test
    void repliesThroughYCloudAndRecordsBothMessages() throws Exception {
        botReplies(REPLY);

        deliver(event("Hola"));
        verifyNoInteractions(conversationService, yCloudClient);
        processor.processDue();

        verify(conversationService).processChannelConversation(business.getId(), digits(customerPhone), "Hola");
        verify(yCloudClient).sendTextMessage(businessPhone, digits(customerPhone), REPLY);
        verifyNoInteractions(metaClient);
        assertThat(history()).extracting(ConversationMessage::getDirection, ConversationMessage::getSenderType,
                        ConversationMessage::getContent)
                .containsExactlyInAnyOrder(
                        org.assertj.core.groups.Tuple.tuple(MessageDirection.INBOUND, MessageSenderType.CUSTOMER, "Hola"),
                        org.assertj.core.groups.Tuple.tuple(MessageDirection.OUTBOUND, MessageSenderType.BOT, REPLY));
        assertThat(conversationRepository.count()).isEqualTo(1);
        assertOutcome(YCloudEventStatus.PROCESSED, YCloudReplyState.SENT);
        assertThat(onlyEvent().getContent()).isNull();
        assertThat(onlyEvent().getReplyText()).isNull();
    }

    @Test
    void inHumanModeOnlyRecordsTheMessage() throws Exception {
        Conversation conversation = new Conversation();
        conversation.setBusinessId(business.getId());
        conversation.setSenderPhone(digits(customerPhone));
        conversation.setStartedAt(Instant.now());
        conversation.setMode(ConversationMode.HUMAN);
        conversationRepository.save(conversation);

        deliver(event("Necesito hablar con alguien"));
        processor.processDue();

        assertThat(history()).hasSize(1);
        assertOutcome(YCloudEventStatus.PROCESSED, YCloudReplyState.SKIPPED);
        verifyNoInteractions(conversationService, aiProvider, yCloudClient, metaClient);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "ayer", "2020-01-01T00:00:00Z"})
    void oldOrUndatedMessagesAreRecordedWithoutReply(String sendTime) throws Exception {
        deliver(event("1", customerPhone, businessPhone, "Hola", sendTime));
        processor.processDue();

        assertThat(history()).hasSize(1);
        assertOutcome(YCloudEventStatus.PROCESSED, YCloudReplyState.SKIPPED);
        verifyNoInteractions(conversationService, yCloudClient);
    }

    @ParameterizedTest
    @ValueSource(ints = {14, 16})
    void theAgeLimitIsFifteenMinutes(int minutesAgo) throws Exception {
        botReplies(REPLY);
        String sendTime = Instant.now().minus(minutesAgo, ChronoUnit.MINUTES).toString();

        deliver(event("1", customerPhone, businessPhone, "Hola", sendTime));
        processor.processDue();

        assertOutcome(YCloudEventStatus.PROCESSED,
                minutesAgo < 15 ? YCloudReplyState.SENT : YCloudReplyState.SKIPPED);
    }

    // Duplicados

    @Test
    void aDuplicateDeliveryRunsTheBotAndSendsOnlyOnce() throws Exception {
        botReplies(REPLY);
        String body = event("Hola");

        deliver(body);
        deliver(body);
        processor.processDue();
        deliver(body);
        processor.processDue();

        verify(conversationService, times(1)).processChannelConversation(anyLong(), anyString(), anyString());
        verify(yCloudClient, times(1)).sendTextMessage(anyString(), anyString(), anyString());
        assertThat(history()).hasSize(2);
    }

    // Fallos

    @Test
    void ifOpenAiFailsTheCustomerGetsTheSameNoticeAsInMetaAndTheBotIsNotRetried() throws Exception {
        doThrow(new IllegalStateException("detalle con datos")).when(conversationService)
                .processChannelConversation(anyLong(), anyString(), anyString());

        deliver(event("Hola"));
        processor.processDue();
        expireLease();
        processor.processDue();

        verify(conversationService, times(1)).processChannelConversation(anyLong(), anyString(), anyString());
        verify(yCloudClient, times(1)).sendTextMessage(anyString(), anyString(), contains("tuve un problema"));
        assertOutcome(YCloudEventStatus.FAILED, YCloudReplyState.SENT);
        assertThat(onlyEvent().getDetail()).isEqualTo("Falló el bot: IllegalStateException");
    }

    @Test
    void aRejectedSendIsNotRetried(CapturedOutput output) throws Exception {
        botReplies("respuesta-privada");
        doThrow(new WhatsAppApiException("rechazado")).when(yCloudClient)
                .sendTextMessage(anyString(), anyString(), anyString());

        deliver(event("contenido-privado"));
        processor.processDue();
        expireLease();
        processor.processDue();

        verify(yCloudClient, times(1)).sendTextMessage(anyString(), anyString(), anyString());
        assertOutcome(YCloudEventStatus.FAILED, YCloudReplyState.SEND_FAILED);
        assertThat(onlyEvent().getReplyText()).isEqualTo("respuesta-privada");
        assertThat(history()).extracting(ConversationMessage::getDirection)
                .containsExactly(MessageDirection.INBOUND);
        assertThat(output).doesNotContain("contenido-privado", "respuesta-privada", digits(customerPhone));
    }

    @Test
    void anUncertainSendIsNeverResent() throws Exception {
        botReplies(REPLY);
        doThrow(WhatsAppApiException.deliveryUncertain("sin confirmar")).when(yCloudClient)
                .sendTextMessage(anyString(), anyString(), anyString());

        deliver(event("Hola"));
        processor.processDue();
        expireLease();
        processor.processDue();

        verify(yCloudClient, times(1)).sendTextMessage(anyString(), anyString(), anyString());
        assertOutcome(YCloudEventStatus.FAILED, YCloudReplyState.UNCERTAIN);
    }

    // Reinicios: un Error simula que el proceso muere en ese punto, sin llegar a registrar nada más.

    @Test
    void aCrashWhileSendingDoesNotResend() throws Exception {
        botReplies(REPLY);
        doThrow(new AssertionError("caída simulada")).when(yCloudClient)
                .sendTextMessage(anyString(), anyString(), anyString());
        deliver(event("Hola"));
        assertThatThrownBy(processor::processDue).hasMessage("caída simulada");
        assertOutcome(YCloudEventStatus.PENDING, YCloudReplyState.SENDING);

        // Mientras el plazo no vence, no se toca.
        processor.processDue();
        assertOutcome(YCloudEventStatus.PENDING, YCloudReplyState.SENDING);

        expireLease();
        processor.processDue();

        assertOutcome(YCloudEventStatus.FAILED, YCloudReplyState.UNCERTAIN);
        verify(yCloudClient, times(1)).sendTextMessage(anyString(), anyString(), anyString());
    }

    @Test
    void aReplyGeneratedBeforeACrashIsSentWithoutRunningTheBotAgain() throws Exception {
        deliver(event("Hola"));
        leaveReady();

        processor.processDue();

        verify(yCloudClient).sendTextMessage(businessPhone, digits(customerPhone), REPLY);
        verifyNoInteractions(conversationService);
        assertOutcome(YCloudEventStatus.PROCESSED, YCloudReplyState.SENT);
    }

    @Test
    void aRecoveredReplyIsNotSentIfTheMessageIsAlreadyOld() throws Exception {
        deliver(event("Hola"));
        leaveReady();
        jdbcTemplate.update("update ycloud_webhook_events set send_time = dateadd('HOUR', -1, current_timestamp)");

        processor.processDue();

        verifyNoInteractions(yCloudClient);
        assertOutcome(YCloudEventStatus.FAILED, YCloudReplyState.SEND_FAILED);
    }

    private void leaveReady() {
        jdbcTemplate.update("update ycloud_webhook_events set reply_state = 'READY', reply_text = ?", REPLY);
    }

    // Citas reales

    @Test
    void neitherRedeliveriesNorACrashCreateASecondAppointment() throws Exception {
        Instant slot = setUpBookableBusiness();
        String booking = "Quiero reservar un corte el lunes a las 9";
        when(aiProvider.generateResponse(anyString(), eq(booking))).thenReturn(
                "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: Corte\nSTART_AT: " + slot
                        + "\nCONFIDENCE: 0.9\nREPLY: x");

        deliver(event(booking));
        processor.processDue();
        verify(yCloudClient).sendTextMessage(anyString(), anyString(), contains("¿Confirmás?"));
        assertThat(appointments()).isZero();

        // El proceso muere justo después de crear la cita, antes de guardar la respuesta.
        doAnswer(invocation -> {
            invocation.callRealMethod();
            throw new AssertionError("caída simulada");
        }).when(conversationService).processChannelConversation(anyLong(), anyString(), eq("Sí"));
        String confirmation = event("Sí");
        deliver(confirmation);
        assertThatThrownBy(processor::processDue).hasMessage("caída simulada");
        assertThat(appointments()).isEqualTo(1);

        reset(conversationService);
        deliver(confirmation);
        expireLease();
        processor.processDue();

        assertThat(appointments()).isEqualTo(1);
        verify(conversationService, never()).processChannelConversation(anyLong(), anyString(), anyString());
        assertThat(eventRepository.findAll())
                .filteredOn(stored -> stored.getProcessingStatus() == YCloudEventStatus.FAILED)
                .singleElement()
                .satisfies(stored -> assertThat(stored.getReplyState()).isEqualTo(YCloudReplyState.GENERATING));
    }

    private int appointments() {
        return jdbcTemplate.queryForObject("select count(*) from appointments where business_id = ?",
                Integer.class, business.getId());
    }

    /** Un negocio con servicio, profesional, horario y cliente, pasado a YCloud. */
    private Instant setUpBookableBusiness() throws Exception {
        RegisterRequest register = new RegisterRequest();
        register.setOwnerFirstName("Ana");
        register.setOwnerLastName("Gómez");
        register.setEmail("ycloud-" + UUID.randomUUID() + "@example.com");
        register.setPassword("supersecret123");
        register.setBusinessName("Peluquería " + UUID.randomUUID());
        register.setBusinessPhone("+595981000000");
        register.setBusinessTimezone("America/Asuncion");
        JsonNode owner = created("/api/auth/register", null, register);
        String token = owner.path("accessToken").asText();

        CreateServiceRequest service = new CreateServiceRequest();
        service.setName("Corte");
        service.setDurationMinutes(30);
        service.setPrice(new BigDecimal("10.00"));
        service.setColor("#3B82F6");
        long serviceId = created("/api/services", token, service).path("id").asLong();

        CreateEmployeeRequest employee = new CreateEmployeeRequest();
        employee.setFirstName("Juan");
        employee.setLastName("Pérez");
        employee.setPhone(randomPhone());
        employee.setColor("#3B82F6");
        employee.setServiceIds(Set.of(serviceId));
        long employeeId = created("/api/employees", token, employee).path("id").asLong();

        CreateCustomerRequest customer = new CreateCustomerRequest();
        customer.setFirstName("Ana");
        customer.setLastName("Gómez");
        customer.setPhone(customerPhone);
        created("/api/customers", token, customer);

        CreateScheduleRequest schedule = new CreateScheduleRequest();
        schedule.setEmployeeId(employeeId);
        schedule.setDayOfWeek(DayOfWeek.MONDAY);
        schedule.setStartTime(LocalTime.of(6, 0));
        schedule.setEndTime(LocalTime.of(22, 0));
        created("/api/schedules", token, schedule);

        Long businessId = jdbcTemplate.queryForObject("select business_id from services where id = ?",
                Long.class, serviceId);
        businessPhone = randomPhone();
        business = businessRepository.findById(businessId).orElseThrow();
        business.setWhatsappProvider(WhatsAppProvider.YCLOUD);
        business.setWhatsappSenderPhone(businessPhone);
        business = businessRepository.save(business);

        ZoneId zone = ZoneId.of("America/Asuncion");
        LocalDate monday = LocalDate.now(zone).with(TemporalAdjusters.next(DayOfWeek.MONDAY));
        return ZonedDateTime.of(monday, LocalTime.of(9, 0), zone).toInstant();
    }

    private JsonNode created(String url, String token, Object body) throws Exception {
        var request = post(url).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(body));
        if (token != null) {
            request.header(HttpHeaders.AUTHORIZATION, "Bearer " + token);
        }
        String response = mockMvc.perform(request).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(response).path("data");
    }

    // Concurrencia, con el repartidor real

    private YCloudEventWorker startWorker() {
        YCloudProperties properties = new YCloudProperties();
        properties.setWebhookPollInterval(Duration.ofMillis(50));
        properties.setWebhookWorkers(2);
        YCloudEventWorker worker = new YCloudEventWorker(processor, properties);
        worker.start();
        return worker;
    }

    private void awaitProcessed(int expected) throws InterruptedException {
        for (int i = 0; i < 200; i++) {
            if (eventRepository.findAll().stream()
                    .filter(stored -> stored.getProcessingStatus() == YCloudEventStatus.PROCESSED)
                    .count() >= expected) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("No se procesaron a tiempo " + expected + " eventos");
    }

    @Test
    void messagesOfOneConversationRunOneByOneAndInOrder() throws Exception {
        AtomicInteger running = new AtomicInteger();
        AtomicInteger maximum = new AtomicInteger();
        List<String> order = new CopyOnWriteArrayList<>();
        doAnswer(invocation -> {
            maximum.accumulateAndGet(running.incrementAndGet(), Math::max);
            order.add(invocation.getArgument(2));
            Thread.sleep(150);
            running.decrementAndGet();
            return new ConversationResponse(REPLY, ConversationIntent.GREETING, 1.0, null);
        }).when(conversationService).processChannelConversation(anyLong(), anyString(), anyString());
        for (String text : List.of("uno", "dos", "tres", "cuatro")) {
            deliver(event(text));
        }

        YCloudEventWorker worker = startWorker();
        try {
            awaitProcessed(4);
        } finally {
            worker.stop();
        }

        assertThat(maximum.get()).isEqualTo(1);
        assertThat(order).containsExactly("uno", "dos", "tres", "cuatro");
        verify(yCloudClient, times(4)).sendTextMessage(anyString(), anyString(), anyString());
    }

    @Test
    void aSlowConversationDoesNotBlockTheOthers() throws Exception {
        CountDownLatch slowStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            if (invocation.<String>getArgument(2).startsWith("lento")) {
                slowStarted.countDown();
                release.await(20, TimeUnit.SECONDS);
            }
            return new ConversationResponse(REPLY, ConversationIntent.GREETING, 1.0, null);
        }).when(conversationService).processChannelConversation(anyLong(), anyString(), anyString());
        // Más mensajes del cliente lento que hilos: no deben ocuparlos a todos.
        deliver(event("lento 1"));
        deliver(event("lento 2"));
        deliver(event("lento 3"));
        String other = randomPhone();
        deliver(event("a", other, businessPhone, "rápido", Instant.now().toString()));

        YCloudEventWorker worker = startWorker();
        try {
            assertThat(slowStarted.await(10, TimeUnit.SECONDS)).isTrue();
            awaitProcessed(1);
            verify(yCloudClient).sendTextMessage(businessPhone, digits(other), REPLY);
            verify(yCloudClient, never()).sendTextMessage(anyString(), eq(digits(customerPhone)), anyString());
            release.countDown();
            awaitProcessed(4);
        } finally {
            release.countDown();
            worker.stop();
        }
    }

    // Aislamiento y Meta

    @Test
    void eachBusinessAnswersFromItsOwnNumber() throws Exception {
        botReplies(REPLY);
        String otherPhone = randomPhone();
        Business other = yCloudBusiness(otherPhone);

        deliver(event("1", customerPhone, businessPhone, "Para el primero", Instant.now().toString()));
        deliver(event("2", customerPhone, otherPhone, "Para el segundo", Instant.now().toString()));
        processor.processDue();

        verify(conversationService).processChannelConversation(business.getId(), digits(customerPhone),
                "Para el primero");
        verify(conversationService).processChannelConversation(other.getId(), digits(customerPhone),
                "Para el segundo");
        verify(yCloudClient).sendTextMessage(eq(businessPhone), any(), any());
        verify(yCloudClient).sendTextMessage(eq(otherPhone), any(), any());
        assertThat(conversationRepository.count()).isEqualTo(2);
        verifyNoInteractions(metaClient);
    }

    @Test
    void aBusinessThatMovedToMetaGetsNoYCloudReply() throws Exception {
        deliver(event("Hola"));
        business.setWhatsappProvider(WhatsAppProvider.META);
        businessRepository.save(business);

        processor.processDue();

        verifyNoInteractions(conversationService, yCloudClient, metaClient);
    }

}
