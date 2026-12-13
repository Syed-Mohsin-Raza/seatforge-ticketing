package com.seatforge.booking.event;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Moves event publication off the request thread.
 *
 * - publish() never blocks and never throws: the booking has already been committed.
 * - A bounded queue protects memory; when it is full the event is dropped with a warning.
 * - On shutdown, queued events get a few seconds to drain.
 *
 * Delivery stays best-effort (see ADR-0004). Events can be lost if the process dies with a
 * non-empty queue; the transactional outbox is the real fix for that window.
 */
public class AsyncNotificationPublisher implements NotificationPublisher, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(AsyncNotificationPublisher.class);

    private final NotificationPublisher delegate;
    private final MeterRegistry registry;
    private final ThreadPoolExecutor executor;

    public AsyncNotificationPublisher(NotificationPublisher delegate, int threads, int queueCapacity) {
        this(delegate, threads, queueCapacity, new SimpleMeterRegistry());
    }

    public AsyncNotificationPublisher(NotificationPublisher delegate, int threads, int queueCapacity,
                                      MeterRegistry registry) {
        this.delegate = delegate;
        this.registry = registry;
        this.executor = new ThreadPoolExecutor(
                threads, threads,
                0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(queueCapacity),
                Thread.ofPlatform().name("event-publisher-", 0).daemon(true).factory(),
                (task, pool) -> {
                    registry.counter("seatforge.events.dropped").increment();
                    PublishTask dropped = (PublishTask) task;
                    log.warn("Event queue is full or stopped; dropping {} event {}",
                            dropped.event().eventType(), dropped.event().eventId());
                });
        Gauge.builder("seatforge.events.queue.depth", executor, e -> e.getQueue().size())
                .register(registry);
    }

    @Override
    public void publish(BookingEvent event) {
        registry.counter("seatforge.events.submitted").increment();
        executor.execute(new PublishTask(delegate, event));
    }

    @Override
    public void destroy() throws InterruptedException {
        executor.shutdown();
        if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
            int abandoned = executor.shutdownNow().size();
            log.warn("Event publisher stopped with {} unpublished events", abandoned);
        }
    }

    private record PublishTask(NotificationPublisher delegate, BookingEvent event) implements Runnable {
        @Override
        public void run() {
            try {
                delegate.publish(event);
            } catch (RuntimeException e) {
                log.error("Event {} {} could not be published: {}",
                        event.eventType(), event.eventId(), e.toString());
            }
        }
    }
}