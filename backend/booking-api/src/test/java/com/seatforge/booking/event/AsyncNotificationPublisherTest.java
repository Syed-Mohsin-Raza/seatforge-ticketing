package com.seatforge.booking.event;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class AsyncNotificationPublisherTest {

    private static BookingEvent event() {
        return new BookingHeldEvent(
                UUID.randomUUID(), Instant.now(), 1L, 2L, 3L, "user", Instant.now().plusSeconds(60));
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void publish_doesNotBlockTheCallerWhileTheBrokerIsSlow() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger delivered = new AtomicInteger();
        NotificationPublisher slowBroker = e -> {
            started.countDown();
            await(release);
            delivered.incrementAndGet();
        };
        AsyncNotificationPublisher publisher = new AsyncNotificationPublisher(slowBroker, 1, 10);

        try {
            // A synchronous implementation would block here until the latch is released.
            assertTimeoutPreemptively(Duration.ofSeconds(2), () -> publisher.publish(event()));
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(delivered.get()).isZero();
        } finally {
            release.countDown();
            publisher.destroy();
        }

        assertThat(delivered.get()).isEqualTo(1);
    }

    @Test
    void aFailingDelegateNeverReachesTheCallerAndDoesNotStopLaterEvents() throws Exception {
        CountDownLatch secondDelivered = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        NotificationPublisher flaky = e -> {
            if (calls.incrementAndGet() == 1) {
                throw new IllegalStateException("broker down");
            }
            secondDelivered.countDown();
        };
        AsyncNotificationPublisher publisher = new AsyncNotificationPublisher(flaky, 1, 10);

        try {
            publisher.publish(event());
            publisher.publish(event());
            assertThat(secondDelivered.await(2, TimeUnit.SECONDS)).isTrue();
        } finally {
            publisher.destroy();
        }
    }

    @Test
    void aFullQueueDropsEventsInsteadOfBlockingOrThrowing() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger delivered = new AtomicInteger();
        NotificationPublisher blocked = e -> {
            started.countDown();
            await(release);
            delivered.incrementAndGet();
        };
        AsyncNotificationPublisher publisher = new AsyncNotificationPublisher(blocked, 1, 1);

        try {
            publisher.publish(event());                                   // occupies the only worker
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
            publisher.publish(event());                                   // fills the only queue slot
            assertTimeoutPreemptively(Duration.ofSeconds(2),
                    () -> publisher.publish(event()));                    // rejected and dropped
        } finally {
            release.countDown();
            publisher.destroy();                                          // drains what was accepted
        }

        assertThat(delivered.get()).isEqualTo(2);
    }

    @Test
    void itCountsSubmittedAndDroppedEvents() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        NotificationPublisher blocked = e -> {
            started.countDown();
            await(release);
        };
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AsyncNotificationPublisher publisher = new AsyncNotificationPublisher(blocked, 1, 1, registry);

        try {
            publisher.publish(event());                                   // running
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
            publisher.publish(event());                                   // queued
            publisher.publish(event());                                   // dropped
            assertThat(registry.get("seatforge.events.queue.depth").gauge().value()).isEqualTo(1.0);
        } finally {
            release.countDown();
            publisher.destroy();
        }

        assertThat(registry.counter("seatforge.events.submitted").count()).isEqualTo(3.0);
        assertThat(registry.counter("seatforge.events.dropped").count()).isEqualTo(1.0);
    }
}