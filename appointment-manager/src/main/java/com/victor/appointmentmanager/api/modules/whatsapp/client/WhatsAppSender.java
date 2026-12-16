package com.victor.appointmentmanager.api.modules.whatsapp.client;

import com.victor.appointmentmanager.api.modules.whatsapp.dto.response.WhatsAppSendMessageResponse;
import com.victor.appointmentmanager.api.modules.whatsapp.dto.ycloud.YCloudSendMessageResponse;
import com.victor.appointmentmanager.api.shared.entity.Business;
import com.victor.appointmentmanager.api.shared.enums.WhatsAppProvider;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * Envía un mensaje de texto por el proveedor de WhatsApp configurado en el negocio. Si ese proveedor
 * falla, la excepción se propaga: nunca se intenta por el otro.
 */
@Component
@RequiredArgsConstructor
public class WhatsAppSender {

    /** Marca un {@code externalMessageId} que es el id interno de YCloud, por no haber llegado el wamid. */
    public static final String YCLOUD_ID_PREFIX = "ycloud:";

    private final WhatsAppClient metaClient;
    private final YCloudClient yCloudClient;

    /** Si el negocio tiene el identificador de emisor que requiere su proveedor. */
    public boolean isConfigured(Business business) {
        return usesYCloud(business)
                ? business.getWhatsappSenderPhone() != null
                : business.getWhatsappPhoneNumberId() != null;
    }

    /**
     * @return identificador con el que se guarda el mensaje en el historial: el wamid de WhatsApp; si
     * YCloud todavía no lo informó, su id interno con el prefijo {@value #YCLOUD_ID_PREFIX}; o
     * {@code null} si el proveedor no devolvió ninguno.
     */
    public String sendText(Business business, String recipientPhone, String message) {
        if (usesYCloud(business)) {
            return externalIdOf(yCloudClient.sendTextMessage(
                    business.getWhatsappSenderPhone(), recipientPhone, message));
        }
        return externalIdOf(metaClient.sendTextMessage(
                business.getWhatsappPhoneNumberId(), recipientPhone, message));
    }

    private static boolean usesYCloud(Business business) {
        return business.getWhatsappProvider() == WhatsAppProvider.YCLOUD;
    }

    private static String externalIdOf(WhatsAppSendMessageResponse response) {
        if (response == null || response.getMessages() == null || response.getMessages().isEmpty()) {
            return null;
        }
        return response.getMessages().get(0).getId();
    }

    private static String externalIdOf(YCloudSendMessageResponse response) {
        if (response == null) {
            return null;
        }
        if (StringUtils.hasText(response.getWamid())) {
            return response.getWamid();
        }
        return StringUtils.hasText(response.getId()) ? YCLOUD_ID_PREFIX + response.getId() : null;
    }

}
