package com.seatforge.booking.event;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

import java.util.List;

/**
 * Wraps the configured publisher (sns or noop, chosen by seatforge.events.publisher)
 * in an asynchronous decorator. Callers inject NotificationPublisher and get the decorator.
 */
@Configuration
public class EventPublishingConfig {

    private static final Logger log = LoggerFactory.getLogger(EventPublishingConfig.class);

    @Bean
    @Primary
    public NotificationPublisher asyncNotificationPublisher(
            List<NotificationPublisher> candidates,
            MeterRegistry registry,
            @Value("${seatforge.events.async.threads:2}") int threads,
            @Value("${seatforge.events.async.queue-capacity:1000}") int queueCapacity) {

        NotificationPublisher delegate = candidates.stream()
                .filter(candidate -> !(candidate instanceof AsyncNotificationPublisher))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(
                        "No NotificationPublisher implementation is active; "
                                + "check seatforge.events.publisher (sns or noop)"));

        log.info("Event publisher: {} (async, {} threads, queue capacity {})",
                delegate.getClass().getSimpleName(), threads, queueCapacity);
        return new AsyncNotificationPublisher(delegate, threads, queueCapacity, registry);
    }
}