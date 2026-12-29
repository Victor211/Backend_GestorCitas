package com.victor.appointmentmanager.api.modules.whatsapp.service.impl;

import com.victor.appointmentmanager.api.modules.whatsapp.config.YCloudProperties;
import com.victor.appointmentmanager.api.modules.whatsapp.repository.YCloudDueEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.mockito.Mockito.after;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class YCloudEventWorkerTest {

    private static final YCloudDueEvent DUE = new YCloudDueEvent(7L, 1L, "+595981000000", "whatsapp.inbound_message.received");

    private final YCloudEventProcessor processor = mock(YCloudEventProcessor.class);
    private final YCloudProperties properties = new YCloudProperties();
    private final YCloudEventWorker worker = new YCloudEventWorker(processor, properties);

    @AfterEach
    void stop() {
        worker.stop();
    }

    @Test
    void processesPendingEventsAsSoonAsTheApplicationStarts() {
        properties.setWebhookPollInterval(Duration.ofHours(1));
        when(processor.findDue()).thenReturn(List.of(DUE));

        worker.start();

        verify(processor, timeout(3000)).process(7L);
    }

    @Test
    void wakeUpProcessesWithoutWaitingForTheNextPoll() {
        properties.setWebhookPollInterval(Duration.ofHours(1));
        worker.start();
        verify(processor, timeout(3000)).findDue();

        worker.wakeUp();

        verify(processor, timeout(3000).times(2)).findDue();
    }

    @Test
    void keepsRunningAfterAFailedCycle() {
        properties.setWebhookPollInterval(Duration.ofMillis(50));
        when(processor.findDue()).thenThrow(new IllegalStateException()).thenReturn(List.of(DUE));

        worker.start();

        verify(processor, timeout(3000).atLeastOnce()).process(7L);
    }

    @Test
    void aFailedEventDoesNotStopItsConversation() {
        properties.setWebhookPollInterval(Duration.ofHours(1));
        when(processor.findDue()).thenReturn(List.of(DUE, new YCloudDueEvent(8L, 1L, "+595981000000", "whatsapp.inbound_message.received")));
        doThrow(new IllegalStateException()).when(processor).process(7L);

        worker.start();

        verify(processor, timeout(3000)).process(8L);
    }

    @Test
    void echoesAreResolvedWithoutWaitingBehindTheirConversation() {
        properties.setWebhookPollInterval(Duration.ofHours(1));
        properties.setWebhookWorkers(1);
        when(processor.findDue()).thenReturn(List.of(DUE,
                new YCloudDueEvent(9L, 1L, "+595981000000", "whatsapp.smb.message.echoes")));
        doAnswer(invocation -> {
            Thread.sleep(2000);
            return null;
        }).when(processor).process(7L);

        worker.start();

        verify(processor, timeout(1000)).process(9L);
    }

    @Test
    void doesNothingWhenDisabled() {
        properties.setWebhookWorkerEnabled(false);

        worker.start();
        worker.wakeUp();

        verify(processor, after(300).never()).findDue();
    }

}
