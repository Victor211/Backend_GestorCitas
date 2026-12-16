package com.victor.appointmentmanager.api.shared.enums;

/** Servicio por el que un negocio envía y recibe sus mensajes de WhatsApp. */
public enum WhatsAppProvider {

    /** WhatsApp Cloud API de Meta. El negocio se identifica por {@code whatsappPhoneNumberId}. */
    META,

    /** YCloud (admite coexistencia con WhatsApp Business). El negocio se identifica por {@code whatsappSenderPhone}. */
    YCLOUD

}
