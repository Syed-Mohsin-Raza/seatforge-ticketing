package com.seatforge.booking.service;

import com.seatforge.booking.TestcontainersConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class RedisCacheStoreIntegrationTest {

    @Autowired
    private CacheStore store;

    @Test
    void usesRedisByDefaultAndRoundTrips() {
        assertThat(store).isInstanceOf(RedisCacheStore.class);
        String key = "it:" + UUID.randomUUID();

        store.put(key, "value", Duration.ofSeconds(30));
        assertThat(store.get(key)).contains("value");

        store.delete(key);
        assertThat(store.get(key)).isEmpty();
    }

    @Test
    void valuesExpire() throws InterruptedException {
        String key = "it:" + UUID.randomUUID();
        store.put(key, "value", Duration.ofMillis(200));

        long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
        while (store.get(key).isPresent() && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }

        assertThat(store.get(key)).isEmpty();
    }
}