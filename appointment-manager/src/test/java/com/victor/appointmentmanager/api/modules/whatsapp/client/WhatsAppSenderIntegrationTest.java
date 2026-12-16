package com.victor.appointmentmanager.api.modules.whatsapp.client;

import com.sun.net.httpserver.HttpServer;
import com.victor.appointmentmanager.api.modules.whatsapp.exception.WhatsAppApiException;
import com.victor.appointmentmanager.api.shared.entity.Business;
import com.victor.appointmentmanager.api.shared.enums.WhatsAppProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Cableado real de Spring (ambos clientes comparten el RestClient.Builder autoconfigurado) contra un
 * servidor HTTP local que hace de Meta y de YCloud. No sale ninguna petición a internet.
 */
@SpringBootTest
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
        "app.ycloud.api-key=test-ycloud-key"
})
class WhatsAppSenderIntegrationTest {

    private record ReceivedRequest(String path, String authorization, String apiKey, String body) {
    }

    private static final List<ReceivedRequest> requests = new CopyOnWriteArrayList<>();
    private static final HttpServer server = startServer();
    private static volatile int yCloudStatus;
    private static volatile String yCloudBody;

    private static HttpServer startServer() {
        try {
            HttpServer httpServer = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            httpServer.createContext("/", exchange -> {
                String path = exchange.getRequestURI().getPath();
                requests.add(new ReceivedRequest(path,
                        exchange.getRequestHeaders().getFirst("Authorization"),
                        exchange.getRequestHeaders().getFirst("X-API-Key"),
                        new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
                boolean yCloud = path.startsWith("/ycloud/");
                byte[] body = (yCloud ? yCloudBody : "{\"messages\":[{\"id\":\"wamid.META\"}]}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(yCloud ? yCloudStatus : 200, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            httpServer.start();
            return httpServer;
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    @DynamicPropertySource
    static void urls(DynamicPropertyRegistry registry) {
        String base = "http://" + server.getAddress().getHostString() + ":" + server.getAddress().getPort();
        registry.add("app.whatsapp.base-url", () -> base + "/meta");
        registry.add("app.ycloud.base-url", () -> base + "/ycloud/v2");
    }

    @AfterAll
    static void stopServer() {
        server.stop(0);
    }

    @Autowired
    private WhatsAppSender sender;

    @BeforeEach
    void reset() {
        requests.clear();
        yCloudStatus = 200;
        yCloudBody = "{\"id\":\"yc-1\",\"wamid\":\"wamid.YC\",\"status\":\"accepted\"}";
    }

    @Test
    void aMetaBusinessSendsOnlyToMetaWithItsOwnCredentials() {
        assertThat(sender.sendText(meta(), "595981000000", "Hola")).isEqualTo("wamid.META");

        assertThat(requests).singleElement().satisfies(request -> {
            assertThat(request.path()).isEqualTo("/meta/v21.0/meta-phone-id/messages");
            assertThat(request.authorization()).isEqualTo("Bearer test-access-token");
            assertThat(request.apiKey()).isNull();
        });
    }

    @Test
    void aYCloudBusinessSendsOnlyToYCloudWithoutTheMetaToken() {
        Business business = yCloud("+595981555555");
        business.setWhatsappPhoneNumberId("meta-phone-id-anterior");

        assertThat(sender.sendText(business, "595981000000", "Hola")).isEqualTo("wamid.YC");

        assertThat(requests).singleElement().satisfies(request -> {
            assertThat(request.path()).isEqualTo("/ycloud/v2/whatsapp/messages/sendDirectly");
            assertThat(request.apiKey()).isEqualTo("test-ycloud-key");
            assertThat(request.authorization()).isNull();
        });
    }

    @Test
    void eachBusinessSendsFromItsOwnNumber() {
        sender.sendText(yCloud("+595981555555"), "595981000000", "Hola");
        sender.sendText(yCloud("+595981666666"), "595981000000", "Hola");

        assertThat(requests).hasSize(2);
        assertThat(requests.get(0).body()).contains("\"from\":\"+595981555555\"").doesNotContain("666666");
        assertThat(requests.get(1).body()).contains("\"from\":\"+595981666666\"").doesNotContain("555555");
    }

    @Test
    void withoutWamidTheYCloudIdIsReturnedWithItsPrefix() {
        yCloudBody = "{\"id\":\"yc-2\",\"status\":\"accepted\"}";

        assertThat(sender.sendText(yCloud("+595981555555"), "595981000000", "Hola")).isEqualTo("ycloud:yc-2");
    }

    @Test
    void withoutAnyIdNullIsReturned() {
        yCloudBody = "{\"status\":\"accepted\"}";

        assertThat(sender.sendText(yCloud("+595981555555"), "595981000000", "Hola")).isNull();
    }

    @Test
    void aYCloudErrorIsNotRetriedNorSentThroughMetaAndMetaKeepsWorking() {
        for (int status : new int[]{429, 500, 503}) {
            requests.clear();
            yCloudStatus = status;
            yCloudBody = "{\"error\":{\"status\":" + status + "}}";

            assertThatThrownBy(() -> sender.sendText(yCloud("+595981555555"), "595981000000", "Hola"))
                    .isInstanceOf(WhatsAppApiException.class);

            assertThat(requests).as("HTTP %s", status).singleElement()
                    .satisfies(request -> assertThat(request.path()).startsWith("/ycloud/"));
        }

        assertThat(sender.sendText(meta(), "595981000000", "Hola")).isEqualTo("wamid.META");
    }

    @Test
    void configuredDependsOnTheIdentifierOfTheBusinessProvider() {
        assertThat(sender.isConfigured(meta())).isTrue();
        assertThat(sender.isConfigured(new Business())).isFalse();
        assertThat(sender.isConfigured(yCloud("+595981555555"))).isTrue();

        Business yCloudWithOldMetaId = yCloud(null);
        yCloudWithOldMetaId.setWhatsappPhoneNumberId("meta-phone-id");
        assertThat(sender.isConfigured(yCloudWithOldMetaId)).isFalse();
    }

    private static Business meta() {
        Business business = new Business();
        business.setWhatsappPhoneNumberId("meta-phone-id");
        return business;
    }

    private static Business yCloud(String senderPhone) {
        Business business = new Business();
        business.setWhatsappProvider(WhatsAppProvider.YCLOUD);
        business.setWhatsappSenderPhone(senderPhone);
        return business;
    }

}
