package com.victor.appointmentmanager.api.modules.whatsapp.service.impl;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Ejecuta de a una las tareas de una misma clave, en orden de llegada; claves distintas no se esperan.
 * Cada bloqueo se descarta cuando nadie lo usa, así el mapa no crece con cada cliente.
 *
 * <p>Vive en memoria: solo ordena el trabajo dentro de una instancia del backend.</p>
 */
class PerKeyLock {

    private final ConcurrentHashMap<String, Entry> entries = new ConcurrentHashMap<>();

    void runExclusively(String key, Runnable task) {
        Entry entry = entries.compute(key, (ignored, current) -> {
            Entry used = current != null ? current : new Entry();
            used.users++;
            return used;
        });
        entry.lock.lock();
        try {
            task.run();
        } finally {
            entry.lock.unlock();
            entries.computeIfPresent(key, (ignored, current) -> --current.users == 0 ? null : current);
        }
    }

    int activeKeys() {
        return entries.size();
    }

    private static final class Entry {
        /** Justo: el que espera hace más tiempo entra primero. */
        private final ReentrantLock lock = new ReentrantLock(true);
        /** Solo se modifica dentro de las operaciones atómicas del mapa. */
        private int users;
    }

}
