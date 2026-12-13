package com.seatforge.booking.web;

import com.seatforge.booking.TestcontainersConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "seatforge.security.metrics-public=true")
@Import(TestcontainersConfiguration.class)
class MetricsEndpointExposedIntegrationTest {

    @Value("${local.server.port}")
    private int port;

    private HttpResponse<String> get(String path) throws Exception {
        return HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void prometheusIsServed_andOtherActuatorEndpointsStayClosed() throws Exception {
        HttpResponse<String> prometheus = get("/actuator/prometheus");
        assertThat(prometheus.statusCode()).isEqualTo(200);
        assertThat(prometheus.body()).contains("jvm_memory_used_bytes");

        assertThat(get("/actuator/info").statusCode()).isIn(401, 403);
    }

    @Test
    void everyResponseCarriesARequestId() throws Exception {
        HttpResponse<String> health = get("/actuator/health");

        assertThat(health.headers().firstValue("X-Request-Id")).isPresent();
    }
}