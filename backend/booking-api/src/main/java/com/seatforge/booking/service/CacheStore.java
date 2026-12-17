package com.seatforge.booking.service;

import java.time.Duration;
import java.util.Optional;

/**
 * Minimal string cache used for read optimisations only. Implementations must never throw because
 * of a backend failure: the cache is never part of correctness.
 */
public interface CacheStore {

    Optional<String> get(String key);

    void put(String key, String value, Duration ttl);

    void delete(String key);
}