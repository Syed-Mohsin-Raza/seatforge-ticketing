package com.seatforge.booking.service;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RedisCacheStoreTest {

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> values = mock(ValueOperations.class);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final RedisCacheStore store = new RedisCacheStore(redis, registry);

    RedisCacheStoreTest() {
        when(redis.opsForValue()).thenReturn(values);
    }

    @Test
    void readsThroughToRedis() {
        when(values.get("k")).thenReturn("v");

        assertThat(store.get("k")).contains("v");
        assertThat(store.get("other")).isEmpty();
    }

    @Test
    void aFailingReadIsAMissAndIsCounted() {
        when(values.get("k")).thenThrow(new IllegalStateException("redis down"));

        assertThat(store.get("k")).isEmpty();
        assertThat(registry.counter("seatforge.cache.errors").count()).isEqualTo(1.0);
    }

    @Test
    void aFailingWriteNeverReachesTheCaller() {
        doThrow(new IllegalStateException("redis down"))
                .when(values).set(anyString(), anyString(), any(Duration.class));

        assertThatCode(() -> store.put("k", "v", Duration.ofSeconds(5))).doesNotThrowAnyException();
        assertThat(registry.counter("seatforge.cache.errors").count()).isEqualTo(1.0);
    }

    @Test
    void aFailingDeleteNeverReachesTheCaller() {
        when(redis.delete("k")).thenThrow(new IllegalStateException("redis down"));

        assertThatCode(() -> store.delete("k")).doesNotThrowAnyException();
        assertThat(registry.counter("seatforge.cache.errors").count()).isEqualTo(1.0);
    }
}