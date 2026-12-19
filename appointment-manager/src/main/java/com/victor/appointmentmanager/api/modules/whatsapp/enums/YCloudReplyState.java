package com.victor.appointmentmanager.api.modules.whatsapp.enums;

/**
 * Avance de la respuesta automática a un mensaje entrante. Se confirma en la base antes de cada paso
 * que no se puede deshacer, para no repetirlo después de un fallo o un reinicio.
 */
public enum YCloudReplyState {
    /** Mensaje ya en el historial; el bot todavía no empezó. Es seguro continuar. */
    WAITING,
    /** El bot está trabajando: pudo haber creado, cambiado o cancelado una cita. No se vuelve a ejecutar. */
    GENERATING,
    /** Respuesta generada y guardada; el envío todavía no empezó. */
    READY,
    /** Envío iniciado y sin resultado registrado. No se reenvía. */
    SENDING,
    /** El proveedor aceptó el mensaje. */
    SENT,
    /** No correspondía responder (modo HUMAN, mensaje antiguo, sin fecha, respuesta vacía). */
    SKIPPED,
    /** El envío falló y se sabe que el mensaje no salió. */
    SEND_FAILED,
    /** No se sabe si el mensaje salió. */
    UNCERTAIN
}
