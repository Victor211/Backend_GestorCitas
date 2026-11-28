package com.victor.appointmentmanager.api.modules.whatsapp.service.impl;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PerKeyLockTest {

    private final PerKeyLock lock = new PerKeyLock();
    private final ExecutorService pool = Executors.newFixedThreadPool(4);

    @AfterEach
    void tearDown() {
        pool.shutdownNow();
    }

    @Test
    void tasksOfTheSameKeyRunOneAtATimeWhileOtherKeysDoNotWait() throws Exception {
        CountDownLatch firstRunning = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Future<?> first = pool.submit(() -> lock.runExclusively("1:595981", () -> {
            firstRunning.countDown();
            awaitQuietly(release);
        }));
        assertThat(firstRunning.await(5, TimeUnit.SECONDS)).isTrue();

        Future<?> sameKey = pool.submit(() -> lock.runExclusively("1:595981", () -> { }));
        Future<?> otherKey = pool.submit(() -> lock.runExclusively("1:595982", () -> { }));

        otherKey.get(5, TimeUnit.SECONDS);
        assertThatThrownBy(() -> sameKey.get(300, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);

        release.countDown();
        first.get(5, TimeUnit.SECONDS);
        sameKey.get(5, TimeUnit.SECONDS);
        assertThat(lock.activeKeys()).isZero();
    }

    @Test
    void aFailingTaskReleasesTheKey() {
        assertThatThrownBy(() -> lock.runExclusively("1:595981", () -> {
            throw new IllegalStateException("fallo");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(lock.activeKeys()).isZero();
        lock.runExclusively("1:595981", () -> { });
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

}
