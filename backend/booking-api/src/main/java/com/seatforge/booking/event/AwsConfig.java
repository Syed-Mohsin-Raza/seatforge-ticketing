package com.seatforge.booking.event;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sns.SnsClient;

import java.net.URI;
import java.time.Duration;

@Configuration
public class AwsConfig {

    /**
     * Explicit keys (local development against LocalStack) win; otherwise the AWS default
     * credential chain is used, which on ECS means the task role.
     */
    @Bean
    public SnsClient snsClient(
            @Value("${seatforge.aws.region:ap-south-1}") String region,
            @Value("${seatforge.aws.endpoint:}") String endpoint,
            @Value("${seatforge.aws.access-key:}") String accessKey,
            @Value("${seatforge.aws.secret-key:}") String secretKey) {

        var builder = SnsClient.builder()
                .region(Region.of(region))
                // Bound how long one publish (including SDK retries) can occupy a worker.
                .overrideConfiguration(ClientOverrideConfiguration.builder()
                        .apiCallTimeout(Duration.ofSeconds(3))
                        .apiCallAttemptTimeout(Duration.ofSeconds(1))
                        .build());

        if (!accessKey.isBlank() && !secretKey.isBlank()) {
            builder.credentialsProvider(StaticCredentialsProvider.create(
                    AwsBasicCredentials.create(accessKey, secretKey)));
        } else {
            builder.credentialsProvider(DefaultCredentialsProvider.builder().build());
        }

        if (endpoint != null && !endpoint.isBlank()) {
            builder.endpointOverride(URI.create(endpoint));
        }

        return builder.build();
    }
}