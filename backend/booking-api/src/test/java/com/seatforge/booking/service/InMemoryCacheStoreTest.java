package com.seatforge.booking.service;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class InMemoryCacheStoreTest {

    private final AtomicLong nanos = new AtomicLong(0);

    private InMemoryCacheStore store(int maxEntries) {
        return new InMemoryCacheStore(nanos::get, maxEntries);
    }

    private void advance(Duration duration) {
        nanos.addAndGet(duration.toNanos());
    }

    @Test
    void returnsWhatWasStored() {
        InMemoryCacheStore store = store(10);
        store.put("k", "v", Duration.ofSeconds(10));

        assertThat(store.get("k")).contains("v");
        assertThat(store.get("missing")).isEmpty();
    }

    @Test
    void entriesExpireAfterTheirTtl() {
        InMemoryCacheStore store = store(10);
        store.put("k", "v", Duration.ofSeconds(10));

        advance(Duration.ofSeconds(9));
        assertThat(store.get("k")).contains("v");

        advance(Duration.ofSeconds(2));
        assertThat(store.get("k")).isEmpty();
        assertThat(store.size()).isZero();
    }

    @Test
    void overwritingRefreshesTheTtl() {
        InMemoryCacheStore store = store(10);
        store.put("k", "old", Duration.ofSeconds(10));
        advance(Duration.ofSeconds(8));
        store.put("k", "new", Duration.ofSeconds(10));
        advance(Duration.ofSeconds(8));

        assertThat(store.get("k")).contains("new");
    }

    @Test
    void deleteRemovesTheEntry() {
        InMemoryCacheStore store = store(10);
        store.put("k", "v", Duration.ofSeconds(10));

        store.delete("k");

        assertThat(store.get("k")).isEmpty();
    }

    @Test
    void neverGrowsBeyondItsLimit() {
        InMemoryCacheStore store = store(3);

        for (int i = 0; i < 10; i++) {
            store.put("k" + i, "v", Duration.ofMinutes(1));
        }

        assertThat(store.size()).isLessThanOrEqualTo(3);
    }

    @Test
    void prefersEvictingExpiredEntriesWhenFull() {
        InMemoryCacheStore store = store(2);
        store.put("short", "v", Duration.ofSeconds(1));
        store.put("long", "v", Duration.ofSeconds(100));
        advance(Duration.ofSeconds(2));

        store.put("new", "v", Duration.ofSeconds(100));

        assertThat(store.get("long")).contains("v");
        assertThat(store.get("new")).contains("v");
        assertThat(store.get("short")).isEmpty();
    }
}