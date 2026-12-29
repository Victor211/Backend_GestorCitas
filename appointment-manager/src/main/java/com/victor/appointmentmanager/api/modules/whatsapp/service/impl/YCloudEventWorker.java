package com.victor.appointmentmanager.api.modules.whatsapp.service.impl;

import com.victor.appointmentmanager.api.modules.whatsapp.config.YCloudProperties;
import com.victor.appointmentmanager.api.modules.whatsapp.repository.YCloudDueEvent;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Reparte la cola de eventos de YCloud: apenas se admite uno nuevo, al arrancar la aplicación y cada
 * pocos segundos (reintentos). Un conjunto limitado de hilos procesa conversaciones distintas en
 * paralelo; los mensajes de una misma conversación ({@code business_id} + teléfono) van de a uno y en
 * orden de llegada.
 *
 * <p>A diferencia de {@link PerKeyLock}, un mensaje que espera su turno no ocupa un hilo: un cliente
 * que escribe muchos mensajes seguidos usa uno solo. El orden vive en memoria, así que solo vale
 * dentro de una instancia del backend.</p>
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class YCloudEventWorker {

    private static final Duration SHUTDOWN_WAIT = Duration.ofSeconds(20);

    private final YCloudEventProcessor processor;
    private final YCloudProperties properties;
    private final AtomicBoolean wakeUpQueued = new AtomicBoolean();
    /** Eventos en espera por conversación; la clave existe mientras un hilo la está atendiendo. */
    private final Map<String, Queue<Long>> conversations = new HashMap<>();
    /** Eventos ya repartidos y todavía no terminados, para no repartirlos dos veces. */
    private final Set<Long> assigned = new HashSet<>();
    private volatile ScheduledExecutorService dispatcher;
    private volatile ExecutorService workers;
    private volatile boolean stopping;

    @EventListener(ApplicationReadyEvent.class)
    public synchronized void start() {
        if (!properties.isWebhookWorkerEnabled() || dispatcher != null) {
            return;
        }
        workers = Executors.newFixedThreadPool(Math.max(1, properties.getWebhookWorkers()),
                daemonThreads("ycloud-webhook-worker-"));
        dispatcher = Executors.newSingleThreadScheduledExecutor(daemonThreads("ycloud-webhook-dispatcher-"));
        dispatcher.scheduleWithFixedDelay(this::dispatch, 0,
                properties.getWebhookPollInterval().toMillis(), TimeUnit.MILLISECONDS);
    }

    /** Pide procesar cuanto antes. Si no está corriendo, el evento espera en la base. */
    public void wakeUp() {
        ScheduledExecutorService current = dispatcher;
        if (current == null || !wakeUpQueued.compareAndSet(false, true)) {
            return;
        }
        try {
            current.execute(() -> {
                wakeUpQueued.set(false);
                dispatch();
            });
        } catch (RejectedExecutionException ex) {
            wakeUpQueued.set(false);
        }
    }

    private void dispatch() {
        // Nada puede escapar: una excepción cancelaría para siempre la tarea periódica.
        try {
            for (YCloudDueEvent due : processor.findDue()) {
                if (YCloudEchoProcessor.isEcho(due.eventType())) {
                    // Solo toca la base: se resuelve acá para no quedar detrás de una respuesta lenta.
                    processor.process(due.id());
                } else {
                    assign(due);
                }
            }
        } catch (Throwable ex) {
            log.error("Falló el ciclo de procesamiento de eventos de YCloud. causa={}", ex.getClass().getSimpleName());
        }
    }

    private synchronized void assign(YCloudDueEvent due) {
        if (stopping || !assigned.add(due.id())) {
            return;
        }
        String key = due.businessId() + ":" + due.customerPhone();
        Queue<Long> waiting = conversations.get(key);
        if (waiting != null) {
            waiting.add(due.id());
            return;
        }
        Queue<Long> created = new ArrayDeque<>();
        created.add(due.id());
        conversations.put(key, created);
        workers.execute(() -> drain(key));
    }

    private void drain(String key) {
        for (Long id = next(key); id != null; id = next(key)) {
            try {
                processor.process(id);
            } catch (Throwable ex) {
                log.error("Falló el procesamiento de un evento de YCloud. id={}, causa={}",
                        id, ex.getClass().getSimpleName());
            } finally {
                release(id);
            }
        }
    }

    /** El siguiente de la conversación, o {@code null} (y la libera) si no queda ninguno. */
    private synchronized Long next(String key) {
        Long id = stopping ? null : conversations.get(key).poll();
        if (id == null) {
            conversations.remove(key);
        }
        return id;
    }

    private synchronized void release(Long id) {
        assigned.remove(id);
    }

    private static ThreadFactory daemonThreads(String prefix) {
        AtomicInteger number = new AtomicInteger();
        return task -> {
            Thread thread = new Thread(task, prefix + number.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }

    /** Deja terminar lo que está en curso; lo que no empezó queda PENDING en la base. */
    @PreDestroy
    public void stop() {
        stopping = true;
        if (dispatcher == null) {
            return;
        }
        dispatcher.shutdown();
        workers.shutdown();
        try {
            if (!workers.awaitTermination(SHUTDOWN_WAIT.toMillis(), TimeUnit.MILLISECONDS)) {
                log.warn("Se apagó el backend con respuestas de YCloud en curso");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

}
