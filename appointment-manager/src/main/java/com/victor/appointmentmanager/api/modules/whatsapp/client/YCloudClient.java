package com.victor.appointmentmanager.api.modules.whatsapp.client;

import com.victor.appointmentmanager.api.common.util.E164;
import com.victor.appointmentmanager.api.modules.whatsapp.config.YCloudProperties;
import com.victor.appointmentmanager.api.modules.whatsapp.dto.ycloud.YCloudErrorResponse;
import com.victor.appointmentmanager.api.modules.whatsapp.dto.ycloud.YCloudSendMessageRequest;
import com.victor.appointmentmanager.api.modules.whatsapp.dto.ycloud.YCloudSendMessageResponse;
import com.victor.appointmentmanager.api.modules.whatsapp.exception.WhatsAppApiException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.net.ConnectException;
import java.net.UnknownHostException;
import java.net.http.HttpConnectTimeoutException;

/**
 * Toda la comunicación saliente con YCloud queda encapsulada en esta clase. Usa el mismo
 * RestClient.Builder autoconfigurado que {@link MetaWhatsAppClient} (mismos timeouts).
 *
 * <p>Cada llamada hace a lo sumo una petición: nunca se reintenta, porque ante un timeout o un 5xx no
 * se sabe si el mensaje salió y un reintento podría duplicarlo. Los logs llevan solo el estado HTTP,
 * el código de error y el id de la petición: nunca la API key ni el contenido del mensaje.
 */
@Component
@Slf4j
public class YCloudClient {

    static final String API_KEY_HEADER = "X-API-Key";

    private static final String SEND_PATH = "/whatsapp/messages/sendDirectly";
    private static final String FAILED_STATUS = "failed";
    private static final String UNCONFIRMED_MESSAGE = "No se pudo confirmar si YCloud envió el mensaje. "
            + "Revisá la conversación en WhatsApp antes de reenviarlo.";

    private final RestClient restClient;
    private final String apiKey;

    public YCloudClient(RestClient.Builder restClientBuilder, YCloudProperties properties) {
        this.apiKey = properties.getApiKey();
        this.restClient = restClientBuilder.baseUrl(properties.getBaseUrl()).build();
    }

    /**
     * @param from número emisor del negocio, en E.164
     * @param recipientPhone destinatario tal como se guarda (solo dígitos) o ya en E.164
     * @return la respuesta de YCloud, o {@code null} si respondió 2xx sin cuerpo
     * @throws WhatsAppApiException si el mensaje no se envió o no se pudo confirmar que se enviara
     */
    public YCloudSendMessageResponse sendTextMessage(String from, String recipientPhone, String message) {
        if (!StringUtils.hasText(apiKey)) {
            throw new WhatsAppApiException("YCloud no está configurado en el servidor (falta la API key).");
        }
        if (!E164.isValid(from)) {
            throw new WhatsAppApiException("El negocio no tiene un número emisor de YCloud válido.");
        }
        String to = E164.normalize(recipientPhone);
        if (!E164.isValid(to)) {
            throw new WhatsAppApiException("El número del destinatario no tiene un formato internacional válido.");
        }

        YCloudSendMessageResponse response;
        try {
            response = restClient.post()
                    .uri(SEND_PATH)
                    .header(API_KEY_HEADER, apiKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(YCloudSendMessageRequest.text(from, to, message))
                    .retrieve()
                    .body(YCloudSendMessageResponse.class);
        } catch (RestClientResponseException ex) {
            throw fromHttpError(ex);
        } catch (ResourceAccessException ex) {
            if (neverConnected(ex)) {
                log.warn("No se pudo conectar con YCloud");
                throw new WhatsAppApiException("No se pudo conectar con YCloud. El mensaje no se envió.");
            }
            log.warn("Se interrumpió la comunicación con YCloud; resultado del envío desconocido");
            throw WhatsAppApiException.deliveryUncertain(UNCONFIRMED_MESSAGE);
        } catch (RestClientException ex) {
            log.warn("Respuesta de YCloud ilegible; resultado del envío desconocido");
            throw WhatsAppApiException.deliveryUncertain(UNCONFIRMED_MESSAGE);
        }

        if (response != null && reportsFailure(response)) {
            log.warn("YCloud informó el envío como fallido. ycloudId={}, errorCode={}",
                    response.getId(), response.getErrorCode());
            throw new WhatsAppApiException("WhatsApp rechazó el mensaje enviado mediante YCloud.");
        }
        return response;
    }

    private static boolean reportsFailure(YCloudSendMessageResponse response) {
        return FAILED_STATUS.equalsIgnoreCase(response.getStatus())
                || StringUtils.hasText(response.getErrorCode())
                || (response.getWhatsappApiError() != null && !response.getWhatsappApiError().isNull());
    }

    private static WhatsAppApiException fromHttpError(RestClientResponseException ex) {
        YCloudErrorResponse.Error error = readError(ex);
        int status = ex.getStatusCode().value();
        log.warn("YCloud respondió con error. httpStatus={}, code={}, requestId={}",
                status, error != null ? error.code() : null, error != null ? error.requestId() : null);

        if (ex.getStatusCode().is5xxServerError()) {
            return WhatsAppApiException.deliveryUncertain(UNCONFIRMED_MESSAGE);
        }
        return new WhatsAppApiException(switch (status) {
            case 400 -> "YCloud rechazó el mensaje por datos inválidos. El mensaje no se envió.";
            case 401 -> "YCloud rechazó la API key configurada. El mensaje no se envió.";
            case 403 -> "La cuenta de YCloud no tiene permiso para enviar este mensaje. El mensaje no se envió.";
            case 429 -> "YCloud está limitando los envíos. El mensaje no se envió; probá de nuevo en unos minutos.";
            default -> "YCloud rechazó el mensaje. El mensaje no se envió.";
        });
    }

    private static YCloudErrorResponse.Error readError(RestClientResponseException ex) {
        try {
            YCloudErrorResponse body = ex.getResponseBodyAs(YCloudErrorResponse.class);
            return body != null ? body.error() : null;
        } catch (RuntimeException unreadable) {
            return null;
        }
    }

    private static boolean neverConnected(Throwable ex) {
        for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
            if (cause instanceof HttpConnectTimeoutException || cause instanceof ConnectException
                    || cause instanceof UnknownHostException) {
                return true;
            }
        }
        return false;
    }

}
