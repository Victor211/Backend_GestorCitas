package com.victor.appointmentmanager.api.modules.whatsapp.controller;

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
import com.victor.appointmentmanager.api.modules.whatsapp.client.WhatsAppClient;
import com.victor.appointmentmanager.api.modules.whatsapp.client.YCloudClient;
import com.victor.appointmentmanager.api.modules.whatsapp.dto.ycloud.YCloudSendMessageResponse;
import com.victor.appointmentmanager.api.modules.whatsapp.entity.YCloudWebhookEvent;
import com.victor.appointmentmanager.api.modules.whatsapp.enums.YCloudEventStatus;
import com.victor.appointmentmanager.api.modules.whatsapp.enums.YCloudReplyState;
import com.victor.appointmentmanager.api.modules.whatsapp.exception.WhatsAppApiException;
import com.victor.appointmentmanager.api.modules.whatsapp.repository.YCloudWebhookEventRepository;
import com.victor.appointmentmanager.api.modules.whatsapp.service.impl.YCloudEventProcessor;
import com.victor.appointmentmanager.api.shared.entity.Business;
import com.victor.appointmentmanager.api.shared.enums.WhatsAppProvider;
import com.victor.appointmentmanager.api.shared.repository.BusinessRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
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
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Coexistencia: ecos de WhatsApp Business, modo HUMAN y reactivación. Proveedores y bot simulados. */
@SpringBootTest
@AutoConfigureMockMvc
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.ANY)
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
        "app.ycloud.webhook-secret=" + YCloudCoexistenceIntegrationTest.SECRET,
        "app.ycloud.webhook-worker-enabled=false"
})
class YCloudCoexistenceIntegrationTest {

    static final String SECRET = "whsec_dummy_for_tests";

    private static final String ECHO = "whatsapp.smb.message.echoes";
    private static final String BOT_REPLY = "Respuesta del bot";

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

    private String token;
    private Business business;
    private String businessPhone;
    private String customerPhone;

    @BeforeEach
    void setUp() throws Exception {
        eventRepository.deleteAll();
        messageRepository.deleteAll();
        conversationRepository.deleteAll();
        businessPhone = randomPhone();
        customerPhone = randomPhone();

        RegisterRequest register = new RegisterRequest();
        register.setOwnerFirstName("Ana");
        register.setOwnerLastName("Gómez");
        register.setEmail("coex-" + UUID.randomUUID() + "@example.com");
        register.setPassword("supersecret123");
        register.setBusinessName("Coexistencia " + UUID.randomUUID());
        register.setBusinessPhone("+595981000000");
        register.setBusinessTimezone("America/Asuncion");
        String response = mockMvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(register)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        token = objectMapper.readTree(response).path("data").path("accessToken").asText();
        Long businessId = jdbcTemplate.queryForObject("select max(id) from businesses", Long.class);
        business = toYCloud(businessRepository.findById(businessId).orElseThrow(), businessPhone);

        doReturn(new ConversationResponse(BOT_REPLY, ConversationIntent.GREETING, 1.0, null))
                .when(conversationService).processChannelConversation(anyLong(), anyString(), anyString());
        sendReturns("wamid.api");
    }

    private Business toYCloud(Business target, String phone) {
        target.setWhatsappProvider(WhatsAppProvider.YCLOUD);
        target.setWhatsappSenderPhone(phone);
        return businessRepository.save(target);
    }

    private Business otherBusiness(String phone) {
        Business other = new Business();
        other.setName("Otro " + phone);
        other.setTimezone("America/Asuncion");
        other.setActive(true);
        return toYCloud(other, phone);
    }

    private static String randomPhone() {
        return "+59598" + ThreadLocalRandom.current().nextInt(1_000_000, 9_999_999);
    }

    private static String digits(String phone) {
        return phone.substring(1);
    }

    private static YCloudSendMessageResponse response(String id, String wamid) {
        YCloudSendMessageResponse response = mock(YCloudSendMessageResponse.class);
        when(response.getId()).thenReturn(id);
        when(response.getWamid()).thenReturn(wamid);
        return response;
    }

    private void sendReturns(String wamid) {
        YCloudSendMessageResponse sent = response("yc_api", wamid);
        when(yCloudClient.sendTextMessage(anyString(), anyString(), anyString())).thenReturn(sent);
    }

    // Webhooks

    private static String inbound(String id, String from, String to, String text) {
        return """
                {"id":"evt_%s","type":"whatsapp.inbound_message.received",
                 "whatsappInboundMessage":{"id":"yc_%s","wamid":"wamid.%s","from":"%s","to":"%s",
                   "type":"text","text":{"body":"%s"},"sendTime":"%s"}}"""
                .formatted(id, id, id, from, to, text, Instant.now());
    }

    private String inbound(String text) {
        return inbound(UUID.randomUUID().toString(), customerPhone, businessPhone, text);
    }

    private static String echo(String type, String eventId, String ycloudId, String wamid, String from, String to,
                               String messageType, Instant sendTime) {
        String text = "text".equals(messageType) ? ",\"text\":{\"body\":\"Te atiendo yo\"}" : "";
        return """
                {"id":"%s","type":"%s","apiVersion":"v2",
                 "whatsappMessage":{"id":"%s","wamid":"%s","status":"sent","from":"%s","to":"%s",
                   "toUserId":"US.123","type":"%s"%s,"sendTime":"%s"}}"""
                .formatted(eventId, type, ycloudId, wamid, from, to, messageType, text, sendTime);
    }

    private String echo(String ycloudId, String wamid) {
        return echo(ECHO, "evt_" + UUID.randomUUID(), ycloudId, wamid, businessPhone, customerPhone, "text",
                Instant.now());
    }

    private String humanEcho() {
        String unique = UUID.randomUUID().toString();
        return echo("app_" + unique, "wamid.app." + unique);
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

    /** Como llega en producción mientras el backend está ocupado: en otro hilo. */
    private void deliverFromAnotherThread(String body) throws Exception {
        CompletableFuture.runAsync(() -> {
            try {
                deliver(body);
            } catch (Exception ex) {
                throw new IllegalStateException(ex);
            }
        }).get(20, TimeUnit.SECONDS);
    }

    private Conversation conversation() {
        return conversationRepository.findByBusinessIdAndSenderPhone(business.getId(), digits(customerPhone))
                .orElseThrow();
    }

    private void panel(String action) throws Exception {
        mockMvc.perform(put("/api/conversations/" + conversation().getId() + "/" + action)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isOk());
    }

    private List<ConversationMessage> history() {
        return messageRepository.findAll();
    }

    private YCloudWebhookEvent inboundEvent() {
        return eventRepository.findAll().stream()
                .filter(event -> event.getEventType().startsWith("whatsapp.inbound"))
                .findFirst().orElseThrow();
    }

    private void makeDue() {
        jdbcTemplate.update("update ycloud_webhook_events set next_attempt_at = dateadd('MINUTE', -1, current_timestamp)");
    }

    // Eco de una persona

    @ParameterizedTest
    @ValueSource(strings = {ECHO, "whatsapp.smb.message.created"})
    void aMessageFromTheBusinessAppIsRecordedAndTakesOverTheConversation(String type) throws Exception {
        deliver(echo(type, "evt_1", "app_1", "wamid.app.1", businessPhone, customerPhone, "text", Instant.now()));

        assertThat(conversation().getMode()).isEqualTo(ConversationMode.HUMAN);
        assertThat(conversation().getLastMessagePreview()).isEqualTo("Te atiendo yo");
        assertThat(conversation().getLastMessageAt()).isNotNull();
        assertThat(conversation().getUnreadCount()).isZero();
        assertThat(history()).extracting(ConversationMessage::getDirection, ConversationMessage::getSenderType,
                        ConversationMessage::getContent, ConversationMessage::getExternalMessageId)
                .containsExactly(tuple(MessageDirection.OUTBOUND, MessageSenderType.HUMAN, "Te atiendo yo",
                        "wamid.app.1"));
        verifyNoInteractions(conversationService, aiProvider, yCloudClient, metaClient);
    }

    @ParameterizedTest
    @ValueSource(strings = {"image", "audio", "document", "algo_nuevo"})
    void nonTextMessagesFromTheAppAlsoTakeOver(String messageType) throws Exception {
        deliver(echo(ECHO, "evt_1", "app_1", "wamid.app.1", businessPhone, customerPhone, messageType, Instant.now()));

        assertThat(conversation().getMode()).isEqualTo(ConversationMode.HUMAN);
        assertThat(history()).singleElement()
                .satisfies(message -> assertThat(message.getContent()).startsWith("["));
    }

    @Test
    void aRepeatedEchoIsStoredOnce() throws Exception {
        String body = humanEcho();

        deliver(body);
        deliver(body);
        processor.processDue();

        assertThat(history()).hasSize(1);
        assertThat(eventRepository.count()).isEqualTo(1);
    }

    @Test
    void laterCustomerMessagesAreRecordedWithoutReply() throws Exception {
        deliver(humanEcho());

        deliver(inbound("¿Seguís ahí?"));
        processor.processDue();

        assertThat(history()).hasSize(2);
        assertThat(inboundEvent().getReplyState()).isEqualTo(YCloudReplyState.SKIPPED);
        verifyNoInteractions(conversationService, yCloudClient);
    }

    @Test
    void onlyThatConversationOfThatBusinessChanges() throws Exception {
        String otherCustomer = randomPhone();
        String otherPhone = randomPhone();
        Business other = otherBusiness(otherPhone);
        deliver(inbound("a", otherCustomer, businessPhone, "Hola"));
        deliver(inbound("b", customerPhone, otherPhone, "Hola"));
        processor.processDue();

        deliver(humanEcho());

        assertThat(conversationRepository.findAll())
                .extracting(Conversation::getBusinessId, Conversation::getSenderPhone, Conversation::getMode)
                .containsExactlyInAnyOrder(
                        tuple(business.getId(), digits(customerPhone), ConversationMode.HUMAN),
                        tuple(business.getId(), digits(otherCustomer), ConversationMode.BOT),
                        tuple(other.getId(), digits(customerPhone), ConversationMode.BOT));
    }

    @Test
    void echoesFromUnknownNumbersInactiveOrMetaBusinessesAreIgnored() throws Exception {
        deliver(echo(ECHO, "evt_1", "a", "wamid.1", randomPhone(), customerPhone, "text", Instant.now()));
        business.setWhatsappProvider(WhatsAppProvider.META);
        businessRepository.save(business);
        deliver(humanEcho());
        business.setWhatsappProvider(WhatsAppProvider.YCLOUD);
        business.setActive(false);
        businessRepository.save(business);
        deliver(humanEcho());

        assertThat(eventRepository.count()).isZero();
        assertThat(conversationRepository.count()).isZero();
    }

    // Ecos de mensajes propios

    @Test
    void theEchoOfABotReplyDoesNotTakeOver() throws Exception {
        deliver(inbound("Hola"));
        processor.processDue();

        deliver(echo("yc_api", "wamid.api"));

        assertThat(conversation().getMode()).isEqualTo(ConversationMode.BOT);
        assertThat(history()).hasSize(2);
    }

    @Test
    void theEchoIsMatchedByYCloudIdWhenTheWamidWasNotKnownWhenSending() throws Exception {
        sendReturns(null);
        deliver(inbound("Hola"));
        processor.processDue();

        deliver(echo("yc_api", "wamid.assigned.later"));

        assertThat(conversation().getMode()).isEqualTo(ConversationMode.BOT);
        assertThat(history()).hasSize(2);
    }

    @Test
    void anEchoThatArrivesBeforeTheReplyIsStoredWaitsAndIsRecognized() throws Exception {
        YCloudSendMessageResponse sent = response("yc_api", "wamid.api");
        doAnswer(invocation -> {
            deliverFromAnotherThread(echo("yc_api", "wamid.api"));
            assertThat(conversation().getMode()).isEqualTo(ConversationMode.BOT);
            assertThat(history()).hasSize(1);
            return sent;
        }).when(yCloudClient).sendTextMessage(anyString(), anyString(), anyString());

        deliver(inbound("Hola"));
        processor.processDue();

        assertThat(conversation().getMode()).isEqualTo(ConversationMode.BOT);
        assertThat(history()).hasSize(2);
        assertThat(eventRepository.findAll())
                .allSatisfy(event -> assertThat(event.getProcessingStatus()).isEqualTo(YCloudEventStatus.PROCESSED));
    }

    @Test
    void aPersonAnsweringWhileTheReplyIsBeingSentTakesOverRightAfter() throws Exception {
        YCloudSendMessageResponse sent = response("yc_api", "wamid.api");
        doAnswer(invocation -> {
            deliverFromAnotherThread(humanEcho());
            return sent;
        }).when(yCloudClient).sendTextMessage(anyString(), anyString(), anyString());

        deliver(inbound("Hola"));
        processor.processDue();

        assertThat(conversation().getMode()).isEqualTo(ConversationMode.HUMAN);
        assertThat(history()).extracting(ConversationMessage::getSenderType)
                .containsExactlyInAnyOrder(MessageSenderType.CUSTOMER, MessageSenderType.BOT, MessageSenderType.HUMAN);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theEchoOfAManualSendFromAvnexIsNotDuplicated(boolean whileSending) throws Exception {
        deliver(inbound("Hola"));
        processor.processDue();
        panel("takeover");
        YCloudSendMessageResponse sent = response("yc_manual", "wamid.manual");
        doAnswer(invocation -> {
            if (whileSending) {
                deliverFromAnotherThread(echo("yc_manual", "wamid.manual"));
            }
            return sent;
        }).when(yCloudClient).sendTextMessage(anyString(), anyString(), anyString());

        mockMvc.perform(post("/api/conversations/" + conversation().getId() + "/messages")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"Desde el panel\"}"))
                .andExpect(status().is2xxSuccessful());
        if (!whileSending) {
            deliver(echo("yc_manual", "wamid.manual"));
        }
        makeDue();
        processor.processDue();

        assertThat(history()).filteredOn(message -> "wamid.manual".equals(message.getExternalMessageId()))
                .singleElement()
                .satisfies(message -> assertThat(message.getContent()).isEqualTo("Desde el panel"));
        assertThat(history()).hasSize(3);
    }

    @Test
    void afterAnUncertainSendAnUnmatchedEchoIsTreatedAsAPerson() throws Exception {
        doThrow(WhatsAppApiException.deliveryUncertain("sin confirmar")).when(yCloudClient)
                .sendTextMessage(anyString(), anyString(), anyString());
        deliver(inbound("Hola"));
        processor.processDue();

        deliver(echo("yc_unknown", "wamid.unknown"));

        assertThat(conversation().getMode()).isEqualTo(ConversationMode.HUMAN);
    }

    // Intervención mientras el bot trabaja

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aPersonAnsweringWhileOpenAiWorksSuppressesTheReply(boolean fromPanel) throws Exception {
        doAnswer(invocation -> {
            if (fromPanel) {
                CompletableFuture.runAsync(() -> {
                    try {
                        panel("takeover");
                    } catch (Exception ex) {
                        throw new IllegalStateException(ex);
                    }
                }).get(20, TimeUnit.SECONDS);
            } else {
                deliverFromAnotherThread(humanEcho());
                // No espera a que termine el bot.
                assertThat(conversation().getMode()).isEqualTo(ConversationMode.HUMAN);
            }
            return new ConversationResponse(BOT_REPLY, ConversationIntent.GREETING, 1.0, null);
        }).when(conversationService).processChannelConversation(anyLong(), anyString(), anyString());

        deliver(inbound("Hola"));
        processor.processDue();

        verify(yCloudClient, never()).sendTextMessage(anyString(), anyString(), anyString());
        assertThat(inboundEvent().getProcessingStatus()).isEqualTo(YCloudEventStatus.PROCESSED);
        assertThat(inboundEvent().getReplyState()).isEqualTo(YCloudReplyState.SKIPPED);
        assertThat(inboundEvent().getReplyText()).isEqualTo(BOT_REPLY);
        assertThat(history()).noneMatch(message -> message.getSenderType() == MessageSenderType.BOT);
    }

    @Test
    void aPersonAnsweringBeforeARecoveredReplyIsSentSuppressesIt() throws Exception {
        deliver(inbound("Hola"));
        jdbcTemplate.update("update ycloud_webhook_events set reply_state = 'READY', reply_text = 'pendiente'");
        deliver(humanEcho());
        makeDue();

        processor.processDue();

        verify(yCloudClient, never()).sendTextMessage(anyString(), anyString(), anyString());
        assertThat(inboundEvent().getReplyState()).isEqualTo(YCloudReplyState.SKIPPED);
    }

    // Reactivación

    @Test
    void afterReleasingOnlyNewMessagesAreAnswered() throws Exception {
        deliver(humanEcho());
        deliver(inbound("Mientras atiende una persona"));
        processor.processDue();

        panel("release");
        processor.processDue();
        verifyNoInteractions(conversationService, yCloudClient);

        deliver(inbound("Mensaje nuevo"));
        processor.processDue();

        verify(conversationService, times(1))
                .processChannelConversation(business.getId(), digits(customerPhone), "Mensaje nuevo");
        verify(yCloudClient, times(1)).sendTextMessage(anyString(), anyString(), anyString());
    }

    @Test
    void aMessageSentBeforeTheReleaseButProcessedAfterItIsNotAnswered() throws Exception {
        deliver(humanEcho());
        deliver(inbound("Quedó en la cola"));
        Thread.sleep(20);
        panel("release");

        processor.processDue();

        verifyNoInteractions(conversationService, yCloudClient);
    }

    @Test
    void anOldEchoDoesNotUndoARecentRelease() throws Exception {
        deliver(humanEcho());
        panel("release");

        deliver(echo(ECHO, "evt_late", "app_late", "wamid.late", businessPhone, customerPhone, "text",
                Instant.now().minus(1, ChronoUnit.HOURS)));

        assertThat(conversation().getMode()).isEqualTo(ConversationMode.BOT);
        assertThat(history()).hasSize(2);
        verifyNoInteractions(conversationService);

        deliver(humanEcho());
        assertThat(conversation().getMode()).isEqualTo(ConversationMode.HUMAN);
    }

}
