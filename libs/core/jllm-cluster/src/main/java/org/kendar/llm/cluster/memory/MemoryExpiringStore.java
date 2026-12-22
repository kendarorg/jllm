package org.kendar.llm.cluster.memory;

import org.kendar.llm.cluster.ExpiringStore;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * {@link ExpiringStore} in this process. Bounded: at most {@link #MAX_ENTRIES} keys; when full, the expired keys go
 * first, then the ones that would expire soonest.
 */
public final class MemoryExpiringStore implements ExpiringStore {

    public static final int MAX_ENTRIES = 100_000;

    private record Entry(String value, long expires) {
    }

    private final Map<String, Entry> entries = new HashMap<>();
    private final Clock clock;
    private final int maxEntries;

    public MemoryExpiringStore(Clock clock) {
        this(clock, MAX_ENTRIES);
    }

    public MemoryExpiringStore(Clock clock, int maxEntries) {
        this.clock = clock;
        this.maxEntries = Math.max(1, maxEntries);
    }

    static long millis(Duration ttl) {
        if (ttl == null || ttl.isNegative() || ttl.isZero()) throw new IllegalArgumentException("A time to live must be positive");
        return Math.max(1, ttl.toMillis());
    }

    private Entry live(String key, long now) {
        Entry e = entries.get(key);
        if (e == null) return null;
        if (e.expires() <= now) {
            entries.remove(key);
            return null;
        }
        return e;
    }

    @Override
    public synchronized void put(String key, String value, Duration ttl) {
        long now = clock.millis();
        long until = now + millis(ttl);
        if (!entries.containsKey(key)) makeRoom(now);
        entries.put(key, new Entry(value, until));
    }

    @Override
    public synchronized boolean putIfAbsent(String key, String value, Duration ttl) {
        long now = clock.millis();
        long until = now + millis(ttl);
        if (live(key, now) != null) return false;
        makeRoom(now);
        entries.put(key, new Entry(value, until));
        return true;
    }

    @Override
    public synchronized Optional<String> get(String key) {
        Entry e = live(key, clock.millis());
        return e == null ? Optional.empty() : Optional.of(e.value());
    }

    @Override
    public synchronized Optional<String> take(String key) {
        Entry e = live(key, clock.millis());
        if (e == null) return Optional.empty();
        entries.remove(key);
        return Optional.of(e.value());
    }

    @Override
    public synchronized boolean remove(String key) {
        return live(key, clock.millis()) != null && entries.remove(key) != null;
    }

    @Override
    public synchronized Optional<Duration> ttl(String key) {
        long now = clock.millis();
        Entry e = live(key, now);
        return e == null ? Optional.empty() : Optional.of(Duration.ofMillis(e.expires() - now));
    }

    @Override
    public synchronized List<String> keys(String prefix, int max) {
        long now = clock.millis();
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, Entry> e : entries.entrySet()) {
            if (out.size() >= max) break;
            if (e.getKey().startsWith(prefix) && e.getValue().expires() > now) out.add(e.getKey());
        }
        return out;
    }

    @Override
    public synchronized int removePrefix(String prefix) {
        long now = clock.millis();
        int n = 0;
        for (Iterator<Map.Entry<String, Entry>> it = entries.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, Entry> e = it.next();
            if (!e.getKey().startsWith(prefix)) continue;
            if (e.getValue().expires() > now) n++;
            it.remove();
        }
        return n;
    }

    /** Number of keys kept, expired ones included until they are purged. */
    public synchronized int size() {
        return entries.size();
    }

    private void makeRoom(long now) {
        if (entries.size() < maxEntries) return;
        entries.values().removeIf(e -> e.expires() <= now);
        while (entries.size() >= maxEntries) {
            String soonest = null;
            long min = Long.MAX_VALUE;
            for (Map.Entry<String, Entry> e : entries.entrySet()) {
                if (e.getValue().expires() < min) {
                    min = e.getValue().expires();
                    soonest = e.getKey();
                }
            }
            entries.remove(soonest);
        }
    }
}
