package com.seatforge.booking.service;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Optional;

@Component
@ConditionalOnProperty(name = "seatforge.cache.type", havingValue = "redis", matchIfMissing = true)
public class RedisCacheStore implements CacheStore {

    private static final Logger log = LoggerFactory.getLogger(RedisCacheStore.class);

    private final StringRedisTemplate redis;
    private final Counter errors;

    public RedisCacheStore(StringRedisTemplate redis, MeterRegistry registry) {
        this.redis = redis;
        this.errors = registry.counter("seatforge.cache.errors");
    }

    @Override
    public Optional<String> get(String key) {
        try {
            return Optional.ofNullable(redis.opsForValue().get(key));
        } catch (RuntimeException e) {
            failed("get", key, e);
            return Optional.empty();
        }
    }

    @Override
    public void put(String key, String value, Duration ttl) {
        try {
            redis.opsForValue().set(key, value, ttl);
        } catch (RuntimeException e) {
            failed("put", key, e);
        }
    }

    @Override
    public void delete(String key) {
        try {
            redis.delete(key);
        } catch (RuntimeException e) {
            failed("delete", key, e);
        }
    }

    private void failed(String operation, String key, RuntimeException e) {
        errors.increment();
        log.warn("Cache {} failed for key {}: {}", operation, key, e.toString());
    }
}