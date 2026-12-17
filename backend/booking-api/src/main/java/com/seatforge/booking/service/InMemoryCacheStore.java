package com.seatforge.booking.service;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Iterator;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Process-local cache with per-entry expiry and a size bound. Correct for a single instance;
 * with several instances each one has its own copy, so invalidations are not shared.
 */
@Component
@ConditionalOnProperty(name = "seatforge.cache.type", havingValue = "memory")
public class InMemoryCacheStore implements CacheStore {

    private static final int DEFAULT_MAX_ENTRIES = 10_000;

    private record Entry(String value, long expiresAtNanos) {
    }

    private final ConcurrentHashMap<String, Entry> entries = new ConcurrentHashMap<>();
    private final LongSupplier nanoTime;
    private final int maxEntries;

    public InMemoryCacheStore() {
        this(System::nanoTime, DEFAULT_MAX_ENTRIES);
    }

    InMemoryCacheStore(LongSupplier nanoTime, int maxEntries) {
        this.nanoTime = nanoTime;
        this.maxEntries = maxEntries;
    }

    @Override
    public Optional<String> get(String key) {
        Entry entry = entries.get(key);
        if (entry == null) {
            return Optional.empty();
        }
        if (isExpired(entry)) {
            entries.remove(key, entry);
            return Optional.empty();
        }
        return Optional.of(entry.value());
    }

    @Override
    public void put(String key, String value, Duration ttl) {
        if (entries.size() >= maxEntries && !entries.containsKey(key)) {
            makeRoom();
        }
        entries.put(key, new Entry(value, nanoTime.getAsLong() + ttl.toNanos()));
    }

    @Override
    public void delete(String key) {
        entries.remove(key);
    }

    int size() {
        return entries.size();
    }

    private boolean isExpired(Entry entry) {
        return nanoTime.getAsLong() - entry.expiresAtNanos() >= 0;
    }

    private void makeRoom() {
        entries.values().removeIf(this::isExpired);
        if (entries.size() >= maxEntries) {
            Iterator<String> keys = entries.keySet().iterator();
            if (keys.hasNext()) {
                keys.next();
                keys.remove();
            }
        }
    }
}