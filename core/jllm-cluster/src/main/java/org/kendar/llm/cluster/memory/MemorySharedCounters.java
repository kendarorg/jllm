package org.kendar.llm.cluster.memory;

import org.kendar.llm.cluster.SharedCounters;
import org.kendar.llm.cluster.TokenBucket;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * {@link SharedCounters} in this process. Bounded: at most {@link #MAX_ENTRIES} counters and buckets; when full, the
 * expired ones go first, then a bucket that is full again (nothing to remember), then the oldest.
 */
public final class MemorySharedCounters implements SharedCounters {

    public static final int MAX_ENTRIES = 100_000;

    private static final class Counter {
        long value;
        final long expires;

        Counter(long expires) {
            this.expires = expires;
        }
    }

    private static final class Held {
        final TokenBucket.State state;
        long expires;

        Held(TokenBucket.State state, long expires) {
            this.state = state;
            this.expires = expires;
        }
    }

    private final Map<String, Counter> counters = new HashMap<>();
    private final Map<String, Held> buckets = new java.util.LinkedHashMap<>();
    private final Clock clock;
    private final int maxEntries;

    public MemorySharedCounters(Clock clock) {
        this(clock, MAX_ENTRIES);
    }

    public MemorySharedCounters(Clock clock, int maxEntries) {
        this.clock = clock;
        this.maxEntries = Math.max(1, maxEntries);
    }

    private long micros() {
        Instant i = clock.instant();
        return i.getEpochSecond() * 1_000_000L + i.getNano() / 1000;
    }

    @Override
    public synchronized long add(String key, long delta, Duration ttl) {
        long now = clock.millis();
        long life = MemoryExpiringStore.millis(ttl);
        Counter c = counters.get(key);
        if (c == null || c.expires <= now) {
            if (c == null) makeRoom(now);
            c = new Counter(now + life);
            counters.put(key, c);
        }
        c.value += delta;
        return c.value;
    }

    @Override
    public synchronized long get(String key) {
        Counter c = counters.get(key);
        if (c == null) return 0;
        if (c.expires <= clock.millis()) {
            counters.remove(key);
            return 0;
        }
        return c.value;
    }

    @Override
    public synchronized boolean remove(String key) {
        long now = clock.millis();
        Counter c = counters.remove(key);
        Held b = buckets.remove(key);
        return (c != null && c.expires > now) || (b != null && b.expires > now);
    }

    @Override
    public synchronized int removePrefix(String prefix) {
        long now = clock.millis();
        int n = 0;
        for (Iterator<Map.Entry<String, Counter>> it = counters.entrySet().iterator(); it.hasNext(); ) {
            var e = it.next();
            if (!e.getKey().startsWith(prefix)) continue;
            if (e.getValue().expires > now) n++;
            it.remove();
        }
        for (Iterator<Map.Entry<String, Held>> it = buckets.entrySet().iterator(); it.hasNext(); ) {
            var e = it.next();
            if (!e.getKey().startsWith(prefix)) continue;
            if (e.getValue().expires > now) n++;
            it.remove();
        }
        return n;
    }

    @Override
    public synchronized Bucket bucket(String key, BucketOp op, long capacity, Duration window, double amount) {
        if (capacity <= 0) return new Bucket(true, 0, 0);
        long windowMicros = Math.max(1000, window.toNanos() / 1000);
        long now = micros();
        long nowMillis = clock.millis();
        Held h = buckets.get(key);
        if (h == null || h.expires <= nowMillis) {
            if (h == null) makeRoom(nowMillis);
            h = new Held(TokenBucket.full(capacity, windowMicros, now), 0);
            buckets.put(key, h);
        }
        Bucket out = TokenBucket.apply(h.state, op, capacity, windowMicros, amount, now);
        // after two windows a bucket in full debt is full again: nothing left to remember
        h.expires = nowMillis + Math.max(1, 2 * windowMicros / 1000);
        return out;
    }

    /** Counters and buckets kept, expired ones included until they are purged. */
    public synchronized int size() {
        return counters.size() + buckets.size();
    }

    private void makeRoom(long now) {
        if (size() < maxEntries) return;
        counters.values().removeIf(c -> c.expires <= now);
        buckets.values().removeIf(b -> b.expires <= now);
        if (size() < maxEntries) return;
        long micros = micros();
        for (Iterator<Held> it = buckets.values().iterator(); it.hasNext() && size() >= maxEntries; ) {
            TokenBucket.State s = it.next().state;
            double refilled = s.tokens + (micros - s.lastMicros) * ((double) s.capacity / s.windowMicros);
            if (refilled >= s.capacity) it.remove();
        }
        for (Iterator<Held> it = buckets.values().iterator(); it.hasNext() && size() >= maxEntries; ) {
            it.next();
            it.remove();
        }
        for (Iterator<Counter> it = counters.values().iterator(); it.hasNext() && size() >= maxEntries; ) {
            it.next();
            it.remove();
        }
    }
}
