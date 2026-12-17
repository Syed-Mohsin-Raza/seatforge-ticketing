package com.seatforge.booking.service;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class CacheStoreWiringTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(RedisCacheStore.class, InMemoryCacheStore.class)
            .withBean(StringRedisTemplate.class, () -> mock(StringRedisTemplate.class))
            .withBean(MeterRegistry.class, SimpleMeterRegistry::new);

    @Test
    void redisIsTheDefault() {
        runner.run(context -> {
            assertThat(context).hasSingleBean(CacheStore.class);
            assertThat(context.getBean(CacheStore.class)).isInstanceOf(RedisCacheStore.class);
        });
    }

    @Test
    void memoryCanBeSelected() {
        runner.withPropertyValues("seatforge.cache.type=memory").run(context -> {
            assertThat(context).hasSingleBean(CacheStore.class);
            assertThat(context.getBean(CacheStore.class)).isInstanceOf(InMemoryCacheStore.class);
        });
    }

    @Test
    void anUnknownTypeProvidesNoStoreSoStartupFailsFast() {
        runner.withPropertyValues("seatforge.cache.type=bogus").run(context ->
                assertThat(context).doesNotHaveBean(CacheStore.class));
    }
}