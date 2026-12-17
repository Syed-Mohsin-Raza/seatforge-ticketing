package com.seatforge.booking.event;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.sns.SnsClient;

import static org.assertj.core.api.Assertions.assertThat;

class AwsConfigTest {

    @Test
    void buildsAClientWithoutExplicitKeysSoTheDefaultCredentialChainApplies() {
        try (SnsClient client = new AwsConfig().snsClient("ap-south-1", "", "", "")) {
            assertThat(client).isNotNull();
        }
    }

    @Test
    void buildsAClientForALocalEmulatorWithExplicitKeys() {
        try (SnsClient client = new AwsConfig().snsClient("us-east-1", "http://localhost:4566", "test", "test")) {
            assertThat(client).isNotNull();
        }
    }
}