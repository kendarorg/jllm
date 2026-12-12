package org.kendar.llm.web.commons.limits;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The {@link UsageLedger} of one node: in memory since the process started (a restart starts again at zero), bounded
 * by {@link RateLimiter#MAX_BUCKETS} users.
 */
public final class LocalUsageLedger implements UsageLedger {

    private static final class Hits {
        final AtomicLong total = new AtomicLong();
        volatile long last;
        final Map<String, AtomicLong> byKey = new ConcurrentHashMap<>();
    }

    private final Clock clock;
    private final Map<String, Map<String, AtomicLong>> used = new ConcurrentHashMap<>();
    private final Map<String, Hits> hits = new ConcurrentHashMap<>();
    private final Map<String, Long> audited = new ConcurrentHashMap<>();

    public LocalUsageLedger(Clock clock) {
        this.clock = clock;
    }

    @Override
    public void count(String userId, String what, long amount) {
        if (userId == null || amount <= 0) return;
        Map<String, AtomicLong> u = used.get(userId);
        if (u == null) {
            if (used.size() >= RateLimiter.MAX_BUCKETS) return;
            u = used.computeIfAbsent(userId, k -> new ConcurrentHashMap<>());
        }
        u.computeIfAbsent(what, k -> new AtomicLong()).addAndGet(amount);
    }

    @Override
    public Map<String, Long> usedOf(String userId) {
        Map<String, AtomicLong> u = userId == null ? null : used.get(userId);
        Map<String, Long> m = new LinkedHashMap<>();
        for (String k : USED) {
            AtomicLong v = u == null ? null : u.get(k);
            m.put(k, v == null ? 0L : v.get());
        }
        return m;
    }

    @Override
    public void hit(String owner, String key) {
        if (hits.size() >= RateLimiter.MAX_BUCKETS && !hits.containsKey(owner)) return;
        Hits h = hits.computeIfAbsent(owner, k -> new Hits());
        h.total.incrementAndGet();
        h.last = clock.millis();
        h.byKey.computeIfAbsent(key, k -> new AtomicLong()).incrementAndGet();
    }

    @Override
    public Map<String, Object> hitsOf(String userId) {
        Hits h = userId == null ? null : hits.get(userId);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("total", h == null ? 0L : h.total.get());
        m.put("last", h == null ? null : Instant.ofEpochMilli(h.last).toString());
        Map<String, Long> by = new TreeMap<>();
        if (h != null) h.byKey.forEach((k, v) -> by.put(k, v.get()));
        m.put("byKey", by);
        return m;
    }

    @Override
    public Map<String, Long> hitTotals() {
        Map<String, Long> m = new TreeMap<>();
        hits.forEach((k, v) -> m.put(k, v.total.get()));
        return m;
    }

    @Override
    public boolean firstInWindow(String owner, String key, Duration window) {
        long windowId = clock.millis() / Math.max(1, window.toMillis());
        Long previous = audited.put(owner + '\u0000' + key, windowId);
        if (audited.size() > RateLimiter.MAX_BUCKETS) audited.clear();
        return previous == null || previous != windowId;
    }

    @Override
    public void forget(String userId) {
        if (userId == null) return;
        audited.keySet().removeIf(k -> k.startsWith(userId + '\u0000'));
        hits.remove(userId);
        used.remove(userId);
    }
}
