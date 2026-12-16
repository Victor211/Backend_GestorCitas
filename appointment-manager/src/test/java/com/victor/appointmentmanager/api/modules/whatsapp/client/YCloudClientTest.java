package com.victor.appointmentmanager.api.modules.whatsapp.client;

import com.victor.appointmentmanager.api.modules.whatsapp.config.YCloudProperties;
import com.victor.appointmentmanager.api.modules.whatsapp.dto.ycloud.YCloudSendMessageResponse;
import com.victor.appointmentmanager.api.modules.whatsapp.exception.WhatsAppApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.net.ConnectException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

@ExtendWith(OutputCaptureExtension.class)
class YCloudClientTest {

    private static final String URL = "https://api.ycloud.example/v2/whatsapp/messages/sendDirectly";
    private static final String API_KEY = "dummy-ycloud-key";
    private static final String FROM = "+595981555555";
    private static final String TO_STORED = "595981000000";

    private MockRestServiceServer server;
    private YCloudClient client;

    @BeforeEach
    void setUp() {
        client = clientWithKey(API_KEY);
    }

    private YCloudClient clientWithKey(String apiKey) {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        YCloudProperties properties = new YCloudProperties();
        properties.setApiKey(apiKey);
        properties.setBaseUrl("https://api.ycloud.example/v2");
        return new YCloudClient(builder, properties);
    }

    private YCloudSendMessageResponse send() {
        return client.sendTextMessage(FROM, TO_STORED, "Hola");
    }

    @Test
    void sendsTheExpectedRequestOnce() {
        server.expect(once(), requestTo(URL))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("X-API-Key", API_KEY))
                .andExpect(header("Content-Type", MediaType.APPLICATION_JSON_VALUE))
                .andExpect(content().json("""
                        {"from":"+595981555555","to":"+595981000000","type":"text","text":{"body":"Hola"}}
                        """, true))
                .andRespond(withSuccess("""
                        {"id":"yc-1","wamid":"wamid.1","wabaId":"waba-1","from":"+595981555555",
                         "to":"+595981000000","type":"text","status":"accepted","campoNuevo":1}
                        """, MediaType.APPLICATION_JSON));

        YCloudSendMessageResponse response = send();

        server.verify();
        assertThat(response.getId()).isEqualTo("yc-1");
        assertThat(response.getWamid()).isEqualTo("wamid.1");
        assertThat(response.getWabaId()).isEqualTo("waba-1");
        assertThat(response.getStatus()).isEqualTo("accepted");
    }

    @ParameterizedTest
    @ValueSource(strings = {"595981000000", "+595981000000", "+595 981 000-000"})
    void normalizesTheRecipientToE164(String recipient) {
        server.expect(requestTo(URL))
                .andExpect(content().json("{\"to\":\"+595981000000\"}"))
                .andRespond(withSuccess("{\"id\":\"yc-1\"}", MediaType.APPLICATION_JSON));

        client.sendTextMessage(FROM, recipient, "Hola");

        server.verify();
    }

    @Test
    void acceptsAResponseWithoutWamid() {
        server.expect(requestTo(URL))
                .andRespond(withSuccess("{\"id\":\"yc-1\",\"status\":\"accepted\"}", MediaType.APPLICATION_JSON));

        assertThat(send().getWamid()).isNull();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = "   ")
    void withoutApiKeyNoRequestIsMade(String apiKey) {
        client = clientWithKey(apiKey);

        assertThatThrownBy(this::send).isInstanceOf(WhatsAppApiException.class).hasMessageContaining("API key");
        server.verify();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"0981555555", "no es un número"})
    void withoutAValidSenderNoRequestIsMade(String from) {
        assertThatThrownBy(() -> client.sendTextMessage(from, TO_STORED, "Hola"))
                .isInstanceOf(WhatsAppApiException.class).hasMessageContaining("emisor");
        server.verify();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"0981000000", "abc", "123"})
    void withAnInvalidRecipientNoRequestIsMade(String recipient) {
        assertThatThrownBy(() -> client.sendTextMessage(FROM, recipient, "Hola"))
                .isInstanceOf(WhatsAppApiException.class).hasMessageContaining("destinatario");
        server.verify();
    }

    @ParameterizedTest
    @CsvSource({
            "400, datos inválidos",
            "401, rechazó la API key",
            "403, no tiene permiso",
            "429, limitando los envíos",
            "422, El mensaje no se envió",
            "500, No se pudo confirmar",
            "503, No se pudo confirmar"
    })
    void mapsHttpErrorsWithoutRetrying(int status, String expectedMessage) {
        server.expect(once(), requestTo(URL))
                .andRespond(withStatus(HttpStatus.valueOf(status)).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"error\":{\"status\":" + status + ",\"code\":\"X\",\"requestId\":\"req_1\"}}"));

        assertThatThrownBy(this::send).isInstanceOf(WhatsAppApiException.class).hasMessageContaining(expectedMessage);
        server.verify();
    }

    @Test
    void handlesAnErrorBodyThatIsNotJson() {
        server.expect(requestTo(URL))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST).contentType(MediaType.TEXT_HTML).body("<html>"));

        assertThatThrownBy(this::send).isInstanceOf(WhatsAppApiException.class).hasMessageContaining("datos inválidos");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"id\":\"yc-1\",\"status\":\"failed\"}",
            "{\"id\":\"yc-1\",\"errorCode\":\"131026\",\"errorMessage\":\"undeliverable\"}",
            "{\"id\":\"yc-1\",\"whatsappApiError\":{\"code\":\"131047\",\"message\":\"re-engagement\"}}"
    })
    void aSuccessfulHttpResponseReportingAFailureIsAFailure(String body) {
        server.expect(once(), requestTo(URL)).andRespond(withSuccess(body, MediaType.APPLICATION_JSON));

        assertThatThrownBy(this::send).isInstanceOf(WhatsAppApiException.class).hasMessageContaining("rechazó");
        server.verify();
    }

    @Test
    void anUnreadableSuccessfulResponseIsUnconfirmed() {
        server.expect(requestTo(URL)).andRespond(withSuccess("{roto", MediaType.APPLICATION_JSON));

        assertThatThrownBy(this::send).isInstanceOf(WhatsAppApiException.class)
                .hasMessageContaining("No se pudo confirmar");
    }

    @Test
    void aConnectionTimeoutMeansTheMessageWasNotSent() {
        server.expect(once(), requestTo(URL)).andRespond(withException(new HttpConnectTimeoutException("timeout")));

        assertThatThrownBy(this::send).isInstanceOf(WhatsAppApiException.class)
                .hasMessageContaining("El mensaje no se envió");
        server.verify();
    }

    @Test
    void aRefusedConnectionMeansTheMessageWasNotSent() {
        server.expect(once(), requestTo(URL)).andRespond(withException(new ConnectException("refused")));

        assertThatThrownBy(this::send).isInstanceOf(WhatsAppApiException.class)
                .hasMessageContaining("El mensaje no se envió");
    }

    @Test
    void aReadTimeoutIsUnconfirmedAndIsNotRetried() {
        server.expect(once(), requestTo(URL)).andRespond(withException(new HttpTimeoutException("read timed out")));

        assertThatThrownBy(this::send).isInstanceOf(WhatsAppApiException.class)
                .hasMessageContaining("No se pudo confirmar");
        server.verify();
    }

    @Test
    void aConnectionCutIsUnconfirmed() {
        server.expect(once(), requestTo(URL)).andRespond(withException(new IOException("connection reset")));

        assertThatThrownBy(this::send).isInstanceOf(WhatsAppApiException.class)
                .hasMessageContaining("No se pudo confirmar");
    }

    @Test
    void neverLogsTheApiKeyTheMessageOrTheErrorText(CapturedOutput output) {
        server.expect(requestTo(URL))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"error\":{\"code\":\"UNAUTHORIZED\",\"message\":\"bad key " + API_KEY + "\"}}"));

        assertThatThrownBy(() -> client.sendTextMessage(FROM, TO_STORED, "texto-privado"))
                .isInstanceOf(WhatsAppApiException.class)
                .satisfies(ex -> assertThat(ex.getMessage()).doesNotContain(API_KEY));

        assertThat(output).contains("UNAUTHORIZED").doesNotContain(API_KEY).doesNotContain("texto-privado");
    }

}
