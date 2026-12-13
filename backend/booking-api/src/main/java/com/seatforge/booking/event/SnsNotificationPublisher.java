package com.seatforge.booking.event;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sns.model.MessageAttributeValue;
import software.amazon.awssdk.services.sns.model.PublishRequest;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;

@Component
@ConditionalOnProperty(
        name = "seatforge.events.publisher",
        havingValue = "sns",
        matchIfMissing = true)
public class SnsNotificationPublisher implements NotificationPublisher {

    private static final Logger log = LoggerFactory.getLogger(SnsNotificationPublisher.class);

    private final SnsClient snsClient;
    private final JsonMapper jsonMapper;
    private final String topicArn;
    private final MeterRegistry registry;

    public SnsNotificationPublisher(
            SnsClient snsClient,
            JsonMapper jsonMapper,
            @Value("${seatforge.events.topic-arn}") String topicArn,
            MeterRegistry registry) {
        this.snsClient = snsClient;
        this.jsonMapper = jsonMapper;
        this.topicArn = topicArn;
        this.registry = registry;
    }

    @Override
    public void publish(BookingEvent event) {
        try {
            String payload = jsonMapper.writeValueAsString(event);

            PublishRequest request = PublishRequest.builder()
                    .topicArn(topicArn)
                    .message(payload)
                    .messageAttributes(Map.of(
                            "eventType", MessageAttributeValue.builder()
                                    .dataType("String")
                                    .stringValue(event.eventType().name())
                                    .build()))
                    .build();

            var response = snsClient.publish(request);
            registry.counter("seatforge.events.published", "result", "ok").increment();
            log.info("Published {} event {} to SNS (messageId={})",
                    event.eventType(), event.eventId(), response.messageId());
        } catch (Exception e) {
            registry.counter("seatforge.events.published", "result", "failed").increment();
            // One line at ERROR (the event is lost: there is no retry or outbox yet);
            // the full stack trace is available at DEBUG.
            log.error("Failed to publish {} event {} (event lost): {}: {}",
                    event.eventType(), event.eventId(),
                    e.getClass().getSimpleName(), e.getMessage());
            log.debug("Publish failure details", e);
            // Do not rethrow. Booking state is already committed.
        }
    }
}