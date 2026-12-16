package com.victor.appointmentmanager.api.modules.whatsapp.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.victor.appointmentmanager.api.modules.ai.dto.response.ConversationResponse;
import com.victor.appointmentmanager.api.modules.ai.enums.ConversationIntent;
import com.victor.appointmentmanager.api.modules.ai.service.ConversationService;
import com.victor.appointmentmanager.api.modules.conversations.entity.Conversation;
import com.victor.appointmentmanager.api.modules.conversations.enums.ConversationMode;
import com.victor.appointmentmanager.api.modules.conversations.service.ConversationMessageService;
import com.victor.appointmentmanager.api.modules.whatsapp.client.WhatsAppClient;
import com.victor.appointmentmanager.api.modules.whatsapp.client.WhatsAppSender;
import com.victor.appointmentmanager.api.modules.whatsapp.client.YCloudClient;
import com.victor.appointmentmanager.api.modules.whatsapp.config.WhatsAppSignatureValidator;
import com.victor.appointmentmanager.api.shared.enums.WhatsAppProvider;

import static org.mockito.Mockito.verifyNoInteractions;
import com.victor.appointmentmanager.api.modules.whatsapp.dto.response.WhatsAppSendMessageResponse;
import com.victor.appointmentmanager.api.modules.whatsapp.entity.WhatsAppInboundEvent;
import com.victor.appointmentmanager.api.modules.whatsapp.exception.WhatsAppApiException;
import com.victor.appointmentmanager.api.modules.whatsapp.repository.WhatsAppInboundEventRepository;
import com.victor.appointmentmanager.api.shared.entity.Business;
import com.victor.appointmentmanager.api.shared.repository.BusinessRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WhatsAppWebhookServiceImplTest {

    @Mock
    private WhatsAppSignatureValidator signatureValidator;

    @Mock
    private BusinessRepository businessRepository;

    @Mock
    private WhatsAppInboundEventRepository inboundEventRepository;

    @Mock
    private WhatsAppInboundEventTracker eventTracker;

    @Mock
    private ConversationService conversationService;

    @Mock
    private ConversationMessageService conversationMessageService;

    @Mock
    private WhatsAppClient whatsAppClient;

    @Mock
    private YCloudClient yCloudClient;

    private WhatsAppWebhookServiceImpl webhookService;

    private Business business;

    @BeforeEach
    void setUp() {
        webhookService = new WhatsAppWebhookServiceImpl(
                new ObjectMapper(), signatureValidator, businessRepository, inboundEventRepository,
                eventTracker, conversationService, conversationMessageService,
                new WhatsAppSender(whatsAppClient, yCloudClient), "expected-verify-token");

        business = new Business();
        business.setId(1L);
        business.setName("Barbería Central");
        business.setWhatsappPhoneNumberId("PHONE_ID_1");
    }

    private String textMessagePayload(String externalMessageId, String senderPhone, String messageBody) {
        return """
                {
                  "object": "whatsapp_business_account",
                  "entry": [
                    {
                      "id": "WABA_ID",
                      "changes": [
                        {
                          "field": "messages",
                          "value": {
                            "messaging_product": "whatsapp",
                            "metadata": {"display_phone_number": "15550001111", "phone_number_id": "PHONE_ID_1"},
                            "contacts": [{"profile": {"name": "Ana"}, "wa_id": "%s"}],
                            "messages": [
                              {"from": "%s", "id": "%s", "timestamp": "1690000000", "type": "text",
                               "text": {"body": "%s"}}
                            ]
                          }
                        }
                      ]
                    }
                  ]
                }
                """.formatted(senderPhone, senderPhone, externalMessageId, messageBody);
    }

    private String nonTextMessagePayload(String externalMessageId, String senderPhone) {
        return """
                {
                  "object": "whatsapp_business_account",
                  "entry": [
                    {
                      "id": "WABA_ID",
                      "changes": [
                        {
                          "field": "messages",
                          "value": {
                            "metadata": {"phone_number_id": "PHONE_ID_1"},
                            "messages": [
                              {"from": "%s", "id": "%s", "timestamp": "1690000000", "type": "image"}
                            ]
                          }
                        }
                      ]
                    }
                  ]
                }
                """.formatted(senderPhone, externalMessageId);
    }

    private String statusOnlyPayload() {
        return """
                {
                  "object": "whatsapp_business_account",
                  "entry": [
                    {
                      "id": "WABA_ID",
                      "changes": [
                        {
                          "field": "messages",
                          "value": {
                            "metadata": {"phone_number_id": "PHONE_ID_1"},
                            "statuses": [
                              {"id": "wamid.STATUS1", "status": "delivered", "timestamp": "1690000000",
                               "recipient_id": "595981000000"}
                            ]
                          }
                        }
                      ]
                    }
                  ]
                }
                """;
    }

    private WhatsAppInboundEvent existingEvent(Long id) {
        WhatsAppInboundEvent event = new WhatsAppInboundEvent();
        event.setId(id);
        return event;
    }

    private Conversation conversationWithMode(Long id, ConversationMode mode) {
        Conversation conversation = new Conversation();
        conversation.setId(id);
        conversation.setMode(mode);
        return conversation;
    }

    @Test
    void ignoresMessagesForAYCloudBusinessThatKeepsItsOldPhoneNumberId() {
        business.setWhatsappProvider(WhatsAppProvider.YCLOUD);
        business.setWhatsappSenderPhone("+595981555555");
        when(inboundEventRepository.findByExternalMessageId("wamid.YC_OLD")).thenReturn(Optional.empty());
        when(businessRepository.findByWhatsappPhoneNumberIdAndActiveTrue("PHONE_ID_1"))
                .thenReturn(Optional.of(business));

        webhookService.processWebhook(textMessagePayload("wamid.YC_OLD", "595981000000", "Hola"));

        verifyNoInteractions(eventTracker, conversationService, conversationMessageService,
                whatsAppClient, yCloudClient);
    }

    @Test
    void processesTextMessageSuccessfullyAndMarksProcessed() {
        when(inboundEventRepository.findByExternalMessageId("wamid.MSG1")).thenReturn(Optional.empty());
        when(businessRepository.findByWhatsappPhoneNumberIdAndActiveTrue("PHONE_ID_1"))
                .thenReturn(Optional.of(business));
        when(eventTracker.registerReceived(1L, "wamid.MSG1", "595981000000", "text"))
                .thenReturn(existingEvent(100L));

        ConversationResponse conversationResponse = new ConversationResponse(
                "¡Hola! ¿En qué puedo ayudarte?", ConversationIntent.GREETING, 0.9, null);
        when(conversationService.processChannelConversation(1L, "595981000000", "Hola"))
                .thenReturn(conversationResponse);

        WhatsAppSendMessageResponse.SentMessage sentMessage = new WhatsAppSendMessageResponse.SentMessage();
        sentMessage.setId("wamid.OUT1");
        WhatsAppSendMessageResponse sendResponse = new WhatsAppSendMessageResponse();
        sendResponse.setMessages(List.of(sentMessage));
        when(whatsAppClient.sendTextMessage("PHONE_ID_1", "595981000000", "¡Hola! ¿En qué puedo ayudarte?"))
                .thenReturn(sendResponse);

        webhookService.processWebhook(textMessagePayload("wamid.MSG1", "595981000000", "Hola"));

        verify(conversationService).processChannelConversation(1L, "595981000000", "Hola");
        verify(whatsAppClient).sendTextMessage("PHONE_ID_1", "595981000000", "¡Hola! ¿En qué puedo ayudarte?");
        verify(eventTracker).markProcessed(100L);
        verify(eventTracker, never()).markFailed(any(), anyString());

        // INBOUND se guarda con el texto exacto ANTES de invocar al bot; OUTBOUND se guarda DESPUÉS
        // de que Cloud API aceptó el envío, con el id real que devolvió Meta.
        InOrder order = inOrder(conversationMessageService, conversationService, whatsAppClient);
        order.verify(conversationMessageService).recordInbound(1L, "595981000000", "wamid.MSG1", "Hola");
        order.verify(conversationService).processChannelConversation(1L, "595981000000", "Hola");
        order.verify(whatsAppClient).sendTextMessage("PHONE_ID_1", "595981000000", "¡Hola! ¿En qué puedo ayudarte?");
        order.verify(conversationMessageService).recordOutbound(1L, "595981000000", "wamid.OUT1",
                "¡Hola! ¿En qué puedo ayudarte?");
    }

    @Test
    void ignoresMessageWhenBusinessNotFound() {
        when(inboundEventRepository.findByExternalMessageId("wamid.MSG2")).thenReturn(Optional.empty());
        when(businessRepository.findByWhatsappPhoneNumberIdAndActiveTrue("PHONE_ID_1"))
                .thenReturn(Optional.empty());

        webhookService.processWebhook(textMessagePayload("wamid.MSG2", "595981000000", "Hola"));

        verify(eventTracker, never()).registerReceived(any(), any(), any(), any());
        verify(conversationService, never()).processChannelConversation(anyLong(), anyString(), anyString());
    }

    @Test
    void ignoresDuplicateMessage() {
        when(inboundEventRepository.findByExternalMessageId("wamid.MSG3"))
                .thenReturn(Optional.of(existingEvent(5L)));

        webhookService.processWebhook(textMessagePayload("wamid.MSG3", "595981000000", "Hola"));

        verify(businessRepository, never()).findByWhatsappPhoneNumberIdAndActiveTrue(any());
        verify(conversationService, never()).processChannelConversation(anyLong(), anyString(), anyString());
        verify(conversationMessageService, never()).recordInbound(any(), any(), any(), any());
        verify(conversationMessageService, never()).recordOutbound(any(), any(), any(), any());
    }

    @Test
    void payloadWithoutEntriesDoesNotThrow() {
        assertThatCode(() -> webhookService.processWebhook("{\"object\":\"whatsapp_business_account\"}"))
                .doesNotThrowAnyException();

        verify(conversationService, never()).processChannelConversation(anyLong(), anyString(), anyString());
    }

    @Test
    void payloadWithoutMessagesIsIgnoredSafely() {
        String payload = """
                {"object":"whatsapp_business_account","entry":[{"id":"WABA_ID","changes":[
                  {"field":"messages","value":{"metadata":{"phone_number_id":"PHONE_ID_1"}}}
                ]}]}
                """;

        assertThatCode(() -> webhookService.processWebhook(payload)).doesNotThrowAnyException();

        verify(conversationService, never()).processChannelConversation(anyLong(), anyString(), anyString());
    }

    @Test
    void statusUpdateEventIsIgnored() {
        assertThatCode(() -> webhookService.processWebhook(statusOnlyPayload())).doesNotThrowAnyException();

        verify(businessRepository, never()).findByWhatsappPhoneNumberIdAndActiveTrue(any());
        verify(conversationService, never()).processChannelConversation(anyLong(), anyString(), anyString());
    }

    @Test
    void nonTextMessageGetsUnsupportedReplyWithoutCallingConversationService() {
        when(inboundEventRepository.findByExternalMessageId("wamid.MSG4")).thenReturn(Optional.empty());
        when(businessRepository.findByWhatsappPhoneNumberIdAndActiveTrue("PHONE_ID_1"))
                .thenReturn(Optional.of(business));
        when(eventTracker.registerReceived(1L, "wamid.MSG4", "595981000000", "image"))
                .thenReturn(existingEvent(101L));

        webhookService.processWebhook(nonTextMessagePayload("wamid.MSG4", "595981000000"));

        verify(conversationService, never()).processChannelConversation(anyLong(), anyString(), anyString());
        verify(whatsAppClient).sendTextMessage(eq("PHONE_ID_1"), eq("595981000000"),
                eq("Por el momento solo puedo procesar mensajes de texto."));
        verify(eventTracker).markProcessed(101L);
        // ConversationMessage.messageType solo admite TEXT: la imagen se registra con una marca de
        // texto. El aviso de "no puedo procesar" se guarda como OUTBOUND.
        verify(conversationMessageService).recordInbound(1L, "595981000000", "wamid.MSG4", "[imagen]");
        verify(conversationMessageService).recordOutbound(eq(1L), eq("595981000000"), isNull(),
                eq("Por el momento solo puedo procesar mensajes de texto."));
    }

    @Test
    void nonTextMessageInHumanModeIsRecordedButNeverAnswered() {
        when(inboundEventRepository.findByExternalMessageId("wamid.HUMAN2")).thenReturn(Optional.empty());
        when(businessRepository.findByWhatsappPhoneNumberIdAndActiveTrue("PHONE_ID_1"))
                .thenReturn(Optional.of(business));
        when(eventTracker.registerReceived(1L, "wamid.HUMAN2", "595981000000", "image"))
                .thenReturn(existingEvent(203L));
        when(conversationMessageService.recordInbound(1L, "595981000000", "wamid.HUMAN2", "[imagen]"))
                .thenReturn(conversationWithMode(15L, ConversationMode.HUMAN));

        webhookService.processWebhook(nonTextMessagePayload("wamid.HUMAN2", "595981000000"));

        verify(whatsAppClient, never()).sendTextMessage(any(), any(), any());
        verify(conversationService, never()).processChannelConversation(anyLong(), anyString(), anyString());
        verify(eventTracker).markProcessed(203L);
    }

    @Test
    void simultaneousDeliveryOfTheSameMessageIsIgnored() {
        when(inboundEventRepository.findByExternalMessageId("wamid.RACE"))
                .thenReturn(Optional.empty(), Optional.of(existingEvent(9L)));
        when(businessRepository.findByWhatsappPhoneNumberIdAndActiveTrue("PHONE_ID_1"))
                .thenReturn(Optional.of(business));
        when(eventTracker.registerReceived(1L, "wamid.RACE", "595981000000", "text"))
                .thenThrow(new org.springframework.dao.DataIntegrityViolationException("duplicado"));

        assertThatCode(() -> webhookService.processWebhook(
                textMessagePayload("wamid.RACE", "595981000000", "Hola"))).doesNotThrowAnyException();

        verify(conversationService, never()).processChannelConversation(anyLong(), anyString(), anyString());
        verify(whatsAppClient, never()).sendTextMessage(any(), any(), any());
    }

    @Test
    void failureToNotifyTheCustomerStillMarksTheEventFailed() {
        when(inboundEventRepository.findByExternalMessageId("wamid.MSG8")).thenReturn(Optional.empty());
        when(businessRepository.findByWhatsappPhoneNumberIdAndActiveTrue("PHONE_ID_1"))
                .thenReturn(Optional.of(business));
        when(eventTracker.registerReceived(1L, "wamid.MSG8", "595981000000", "text"))
                .thenReturn(existingEvent(105L));
        when(conversationService.processChannelConversation(anyLong(), anyString(), anyString()))
                .thenThrow(new RuntimeException("fallo interno de IA"));
        when(whatsAppClient.sendTextMessage(any(), any(), any()))
                .thenThrow(new WhatsAppApiException("No se pudo enviar el mensaje"));

        webhookService.processWebhook(textMessagePayload("wamid.MSG8", "595981000000", "Hola"));

        // El error que queda registrado es el original, no el del aviso.
        verify(eventTracker).markFailed(105L, "fallo interno de IA");
    }

    @Test
    void marksEventFailedWhenConversationServiceThrows() {
        when(inboundEventRepository.findByExternalMessageId("wamid.MSG5")).thenReturn(Optional.empty());
        when(businessRepository.findByWhatsappPhoneNumberIdAndActiveTrue("PHONE_ID_1"))
                .thenReturn(Optional.of(business));
        when(eventTracker.registerReceived(1L, "wamid.MSG5", "595981000000", "text"))
                .thenReturn(existingEvent(102L));
        when(conversationService.processChannelConversation(anyLong(), anyString(), anyString()))
                .thenThrow(new RuntimeException("fallo interno de IA"));

        webhookService.processWebhook(textMessagePayload("wamid.MSG5", "595981000000", "Hola"));

        verify(eventTracker).markFailed(eq(102L), anyString());
        verify(eventTracker, never()).markProcessed(any());
        // El cliente recibe un aviso en vez de quedarse sin respuesta, y ese aviso queda en el historial.
        verify(whatsAppClient).sendTextMessage(eq("PHONE_ID_1"), eq("595981000000"),
                org.mockito.ArgumentMatchers.startsWith("Disculpá, tuve un problema"));
        // El INBOUND se guarda ANTES de invocar al bot, así que sobrevive aunque el bot falle.
        verify(conversationMessageService).recordInbound(1L, "595981000000", "wamid.MSG5", "Hola");
        verify(conversationMessageService).recordOutbound(eq(1L), eq("595981000000"), isNull(),
                org.mockito.ArgumentMatchers.startsWith("Disculpá, tuve un problema"));
    }

    @Test
    void marksEventFailedWhenSendingReplyFails() {
        when(inboundEventRepository.findByExternalMessageId("wamid.MSG6")).thenReturn(Optional.empty());
        when(businessRepository.findByWhatsappPhoneNumberIdAndActiveTrue("PHONE_ID_1"))
                .thenReturn(Optional.of(business));
        when(eventTracker.registerReceived(1L, "wamid.MSG6", "595981000000", "text"))
                .thenReturn(existingEvent(103L));

        ConversationResponse conversationResponse = new ConversationResponse(
                "Respuesta", ConversationIntent.UNKNOWN, 0.1, null);
        when(conversationService.processChannelConversation(anyLong(), anyString(), anyString()))
                .thenReturn(conversationResponse);
        when(whatsAppClient.sendTextMessage(any(), any(), any()))
                .thenThrow(new WhatsAppApiException("No se pudo enviar el mensaje"));

        webhookService.processWebhook(textMessagePayload("wamid.MSG6", "595981000000", "Hola"));

        verify(eventTracker).markFailed(eq(103L), anyString());
        verify(eventTracker, never()).markProcessed(any());
        // Si lo que falla es el envío, no se intenta un segundo mensaje.
        verify(whatsAppClient, org.mockito.Mockito.times(1)).sendTextMessage(any(), any(), any());
        // El envío nunca llegó a completarse (Cloud API rechazó el mensaje): no hay nada que
        // guardar como OUTBOUND.
        verify(conversationMessageService, never()).recordOutbound(any(), any(), any(), any());
    }

    @Test
    void historyPersistenceFailureDoesNotBlockBotReply() {
        // Requisito explícito del MVP 2 (Fase 1): una falla al persistir el historial nunca debe
        // impedir que el bot responda al cliente ni afectar el resultado del procesamiento.
        when(inboundEventRepository.findByExternalMessageId("wamid.MSG7")).thenReturn(Optional.empty());
        when(businessRepository.findByWhatsappPhoneNumberIdAndActiveTrue("PHONE_ID_1"))
                .thenReturn(Optional.of(business));
        when(eventTracker.registerReceived(1L, "wamid.MSG7", "595981000000", "text"))
                .thenReturn(existingEvent(104L));

        ConversationResponse conversationResponse = new ConversationResponse(
                "Respuesta", ConversationIntent.UNKNOWN, 0.1, null);
        when(conversationService.processChannelConversation(anyLong(), anyString(), anyString()))
                .thenReturn(conversationResponse);
        org.mockito.Mockito.doThrow(new RuntimeException("fallo de base de datos"))
                .when(conversationMessageService).recordInbound(any(), any(), any(), any());
        org.mockito.Mockito.doThrow(new RuntimeException("fallo de base de datos"))
                .when(conversationMessageService).recordOutbound(any(), any(), any(), any());

        webhookService.processWebhook(textMessagePayload("wamid.MSG7", "595981000000", "Hola"));

        verify(whatsAppClient).sendTextMessage("PHONE_ID_1", "595981000000", "Respuesta");
        verify(eventTracker).markProcessed(104L);
        verify(eventTracker, never()).markFailed(any(), anyString());
    }

    // ------------------------------------------------------------------
    // MVP 3 - Fase 1: control BOT/HUMAN
    // ------------------------------------------------------------------

    @Test
    void botModeConversationContinuesRespondingAutomatically() {
        when(inboundEventRepository.findByExternalMessageId("wamid.BOT1")).thenReturn(Optional.empty());
        when(businessRepository.findByWhatsappPhoneNumberIdAndActiveTrue("PHONE_ID_1"))
                .thenReturn(Optional.of(business));
        when(eventTracker.registerReceived(1L, "wamid.BOT1", "595981000000", "text"))
                .thenReturn(existingEvent(200L));
        when(conversationMessageService.recordInbound(1L, "595981000000", "wamid.BOT1", "Hola"))
                .thenReturn(conversationWithMode(15L, ConversationMode.BOT));

        ConversationResponse conversationResponse = new ConversationResponse(
                "¡Hola!", ConversationIntent.GREETING, 0.9, null);
        when(conversationService.processChannelConversation(1L, "595981000000", "Hola"))
                .thenReturn(conversationResponse);
        when(whatsAppClient.sendTextMessage("PHONE_ID_1", "595981000000", "¡Hola!"))
                .thenReturn(new WhatsAppSendMessageResponse());

        webhookService.processWebhook(textMessagePayload("wamid.BOT1", "595981000000", "Hola"));

        verify(conversationService).processChannelConversation(1L, "595981000000", "Hola");
        verify(whatsAppClient).sendTextMessage("PHONE_ID_1", "595981000000", "¡Hola!");
        verify(eventTracker).markProcessed(200L);
    }

    @Test
    void humanModeSkipsAutomaticProcessingButKeepsHistoryAndFinishesSuccessfully() {
        when(inboundEventRepository.findByExternalMessageId("wamid.HUMAN1")).thenReturn(Optional.empty());
        when(businessRepository.findByWhatsappPhoneNumberIdAndActiveTrue("PHONE_ID_1"))
                .thenReturn(Optional.of(business));
        when(eventTracker.registerReceived(1L, "wamid.HUMAN1", "595981000000", "text"))
                .thenReturn(existingEvent(201L));
        when(conversationMessageService.recordInbound(1L, "595981000000", "wamid.HUMAN1", "Hola"))
                .thenReturn(conversationWithMode(15L, ConversationMode.HUMAN));

        webhookService.processWebhook(textMessagePayload("wamid.HUMAN1", "595981000000", "Hola"));

        // El INBOUND sí se persiste (unreadCount/lastMessagePreview ya se actualizaron dentro de
        // recordInbound antes de que este test pueda inspeccionar el resultado).
        verify(conversationMessageService).recordInbound(1L, "595981000000", "wamid.HUMAN1", "Hola");
        // Pero el bot no procesa ni responde: ni OpenAI/ConversationService, ni WhatsApp, ni OUTBOUND.
        verify(conversationService, never()).processChannelConversation(anyLong(), anyString(), anyString());
        verify(whatsAppClient, never()).sendTextMessage(any(), any(), any());
        verify(conversationMessageService, never()).recordOutbound(any(), any(), any(), any());
        // El webhook termina exitosamente: se marca PROCESSED, nunca FAILED.
        verify(eventTracker).markProcessed(201L);
        verify(eventTracker, never()).markFailed(any(), anyString());
    }

    @Test
    void resetCommandInHumanModeDoesNotInvokeBotAndConversationStaysSilenced() {
        when(inboundEventRepository.findByExternalMessageId("wamid.RESET1")).thenReturn(Optional.empty());
        when(businessRepository.findByWhatsappPhoneNumberIdAndActiveTrue("PHONE_ID_1"))
                .thenReturn(Optional.of(business));
        when(eventTracker.registerReceived(1L, "wamid.RESET1", "595981000000", "text"))
                .thenReturn(existingEvent(202L));
        when(conversationMessageService.recordInbound(1L, "595981000000", "wamid.RESET1", "/reset"))
                .thenReturn(conversationWithMode(15L, ConversationMode.HUMAN));

        webhookService.processWebhook(textMessagePayload("wamid.RESET1", "595981000000", "/reset"));

        // /reset nunca llega a ConversationServiceImpl mientras la conversación esté HUMAN: no hay
        // forma de que el cliente reactive el bot por texto, ni de que ConversationState se toque.
        verify(conversationService, never()).processChannelConversation(anyLong(), anyString(), anyString());
        verify(whatsAppClient, never()).sendTextMessage(any(), any(), any());
        verify(eventTracker).markProcessed(202L);
    }

    @Test
    void aSecondMessageOfTheSameCustomerWaitsUntilTheFirstIsAnswered() throws Exception {
        when(inboundEventRepository.findByExternalMessageId(anyString())).thenReturn(Optional.empty());
        when(businessRepository.findByWhatsappPhoneNumberIdAndActiveTrue("PHONE_ID_1"))
                .thenReturn(Optional.of(business));
        when(eventTracker.registerReceived(anyLong(), anyString(), anyString(), anyString()))
                .thenReturn(existingEvent(300L));
        java.util.concurrent.CountDownLatch firstProcessing = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch finishFirst = new java.util.concurrent.CountDownLatch(1);
        java.util.List<String> processed = new java.util.concurrent.CopyOnWriteArrayList<>();
        when(conversationService.processChannelConversation(anyLong(), anyString(), anyString()))
                .thenAnswer(invocation -> {
                    String text = invocation.getArgument(2);
                    processed.add("inicio " + text);
                    if (text.equals("primero")) {
                        firstProcessing.countDown();
                        finishFirst.await(5, java.util.concurrent.TimeUnit.SECONDS);
                    }
                    processed.add("fin " + text);
                    return new ConversationResponse("ok", ConversationIntent.UNKNOWN, 1.0, null);
                });

        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> webhookService.processWebhook(
                    textMessagePayload("wamid.A", "595981000000", "primero")));
            org.assertj.core.api.Assertions.assertThat(
                    firstProcessing.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            var second = pool.submit(() -> webhookService.processWebhook(
                    textMessagePayload("wamid.B", "595981000000", "segundo")));
            org.assertj.core.api.Assertions.assertThatThrownBy(
                            () -> second.get(300, java.util.concurrent.TimeUnit.MILLISECONDS))
                    .isInstanceOf(java.util.concurrent.TimeoutException.class);

            finishFirst.countDown();
            first.get(5, java.util.concurrent.TimeUnit.SECONDS);
            second.get(5, java.util.concurrent.TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        org.assertj.core.api.Assertions.assertThat(processed)
                .containsExactly("inicio primero", "fin primero", "inicio segundo", "fin segundo");
    }

    @Test
    void verifyWebhookAcceptsCorrectModeAndToken() {
        org.assertj.core.api.Assertions.assertThat(
                webhookService.verifyWebhook("subscribe", "expected-verify-token")).isTrue();
    }

    @Test
    void verifyWebhookRejectsIncorrectToken() {
        org.assertj.core.api.Assertions.assertThat(
                webhookService.verifyWebhook("subscribe", "wrong-token")).isFalse();
    }

}
