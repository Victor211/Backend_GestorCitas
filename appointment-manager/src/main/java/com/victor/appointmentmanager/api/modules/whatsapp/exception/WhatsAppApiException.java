package com.victor.appointmentmanager.api.modules.whatsapp.exception;

import com.victor.appointmentmanager.api.common.exception.BusinessException;

public class WhatsAppApiException extends BusinessException {

    private final boolean deliveryUncertain;

    public WhatsAppApiException(String message) {
        this(message, false);
    }

    private WhatsAppApiException(String message, boolean deliveryUncertain) {
        super(message);
        this.deliveryUncertain = deliveryUncertain;
    }

    /** El proveedor pudo haber enviado el mensaje: no se debe reenviar automáticamente. */
    public static WhatsAppApiException deliveryUncertain(String message) {
        return new WhatsAppApiException(message, true);
    }

    public boolean isDeliveryUncertain() {
        return deliveryUncertain;
    }

}
