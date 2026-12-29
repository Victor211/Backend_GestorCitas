package com.victor.appointmentmanager.api.modules.whatsapp.client;

import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;

/**
 * Marca las conversaciones a las que AVNEX les está enviando un mensaje, desde antes de llamar al
 * proveedor hasta que queda en el historial. Mientras tanto no se puede saber si un eco es de ese
 * mismo envío (todavía no hay id con el que compararlo), así que se posterga.
 *
 * <p>Vive en memoria: vale dentro de una instancia del backend.</p>
 */
@Component
public class OutboundSendGuard {

    private final ConcurrentHashMap<String, Integer> sending = new ConcurrentHashMap<>();

    public interface Sending extends AutoCloseable {
        @Override
        void close();
    }

    public Sending begin(Long businessId, String customerPhone) {
        String key = businessId + ":" + customerPhone;
        sending.merge(key, 1, Integer::sum);
        return () -> sending.computeIfPresent(key, (ignored, count) -> count > 1 ? count - 1 : null);
    }

    public boolean isSending(Long businessId, String customerPhone) {
        return sending.containsKey(businessId + ":" + customerPhone);
    }

}
