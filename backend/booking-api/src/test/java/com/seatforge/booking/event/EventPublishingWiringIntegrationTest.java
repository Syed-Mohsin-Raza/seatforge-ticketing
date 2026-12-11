package com.seatforge.booking.event;

import com.seatforge.booking.TestcontainersConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class EventPublishingWiringIntegrationTest {

    @Autowired
    private NotificationPublisher publisher;

    @Test
    void requestThreadsAreGivenTheAsyncDecorator() {
        assertThat(publisher).isInstanceOf(AsyncNotificationPublisher.class);
    }
}