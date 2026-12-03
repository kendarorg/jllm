package org.kendar.llm.web.commons.limits;

import java.time.Clock;
import java.time.Duration;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Token buckets per owner (a user id, an address) and key, in memory and per node: each node counts its own, so behind
 * several nodes a user can get up to the limit on each. A bucket holds {@code limit} tokens and refills at
 * {@code limit} per {@code window}; a request takes what it needs or is refused with the seconds until it fits. The
 * limit is passed with every call, so a changed limit applies at the next call (the bucket is clamped to it).
 * A restart clears every bucket.
 */
public final class RateLimiter {

    /** The most buckets kept; when full, those that are full again (nothing to remember) go first. */
    public static final int MAX_BUCKETS = 50_000;

    /**
     * @param allowed    the call may go on
     * @param retryAfter seconds until the amount fits; 0 when allowed
     */
    public record Result(boolean allowed, long retryAfter) {
        static final Result OK = new Result(true, 0);
    }

    private static final class Bucket {
        double tokens;
        long lastNanos;
        long capacity;
        long windowMillis;

        Bucket(long capacity, long windowMillis, long now) {
            this.tokens = capacity;
            this.capacity = capacity;
            this.windowMillis = windowMillis;
            this.lastNanos = now;
        }

        /** Refills up to now; clamps to a changed limit. */
        void refill(long limit, long windowMs, long now) {
            if (limit != capacity || windowMs != windowMillis) {
                if (limit > capacity) tokens += limit - capacity; // a raised limit applies at once
                capacity = limit;
                windowMillis = windowMs;
                if (tokens > capacity) tokens = capacity;
            }
            double perNano = (double) capacity / (windowMillis * 1_000_000.0);
            tokens = Math.min(capacity, tokens + (now - lastNanos) * perNano);
            lastNanos = now;
        }

        long secondsFor(double amount) {
            double missing = amount - tokens;
            double perSecond = (double) capacity / (windowMillis / 1000.0);
            return Math.max(1, (long) Math.ceil(missing / perSecond));
        }
    }

    private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();
    private final Clock clock;

    public RateLimiter(Clock clock) {
        this.clock = clock;
    }

    private long nanos() {
        java.time.Instant i = clock.instant();
        return i.getEpochSecond() * 1_000_000_000L + i.getNano();
    }

    private static String id(String owner, String key) {
        return owner + '\u0000' + key;
    }

    /**
     * Takes {@code amount} tokens when the bucket has them. A limit {@code <= 0} is no limit.
     *
     * @param limit  tokens per {@code window}
     * @param amount at least 1 for a count; more for bytes or milliseconds. More than the whole limit never fits
     */
    public Result tryAcquire(String owner, String key, long limit, Duration window, double amount) {
        if (limit <= 0) return Result.OK;
        long now = nanos();
        long windowMs = Math.max(1, window.toMillis());
        Bucket b = bucket(owner, key, limit, windowMs, now);
        synchronized (b) {
            b.refill(limit, windowMs, now);
            if (b.tokens >= amount) {
                b.tokens -= amount;
                return Result.OK;
            }
            return refused(b, amount);
        }
    }

    /** Whether at least {@code amount} tokens are there, taking nothing. */
    public Result peek(String owner, String key, long limit, Duration window, double amount) {
        if (limit <= 0) return Result.OK;
        long now = nanos();
        long windowMs = Math.max(1, window.toMillis());
        Bucket b = bucket(owner, key, limit, windowMs, now);
        synchronized (b) {
            b.refill(limit, windowMs, now);
            return b.tokens >= amount ? Result.OK : refused(b, amount);
        }
    }

    /** Takes {@code amount} tokens after the fact (a command that ran): the bucket may go into debt, up to one limit. */
    public void charge(String owner, String key, long limit, Duration window, double amount) {
        if (limit <= 0 || amount <= 0) return;
        long now = nanos();
        long windowMs = Math.max(1, window.toMillis());
        Bucket b = bucket(owner, key, limit, windowMs, now);
        synchronized (b) {
            b.refill(limit, windowMs, now);
            b.tokens = Math.max(-b.capacity, b.tokens - amount);
        }
    }

    /** Tokens used now (limit minus tokens left, never below 0) and the seconds until the bucket is full again. */
    public double[] used(String owner, String key, long limit, Duration window) {
        if (limit <= 0) return new double[]{0, 0};
        long now = nanos();
        long windowMs = Math.max(1, window.toMillis());
        Bucket b = bucket(owner, key, limit, windowMs, now);
        synchronized (b) {
            b.refill(limit, windowMs, now);
            double used = Math.max(0, limit - b.tokens);
            double perSecond = (double) limit / (windowMs / 1000.0);
            return new double[]{used, Math.ceil(used / perSecond)};
        }
    }

    private Result refused(Bucket b, double amount) {
        long retry = amount > b.capacity ? b.windowMillis / 1000 : b.secondsFor(amount);
        return new Result(false, Math.max(1, retry));
    }

    private Bucket bucket(String owner, String key, long limit, long windowMs, long now) {
        String id = id(owner, key);
        Bucket b = buckets.get(id);
        if (b != null) return b;
        if (buckets.size() >= MAX_BUCKETS) evict(now);
        return buckets.computeIfAbsent(id, k -> new Bucket(limit, windowMs, now));
    }

    private void evict(long now) {
        for (Iterator<Map.Entry<String, Bucket>> it = buckets.entrySet().iterator(); it.hasNext(); ) {
            Bucket b = it.next().getValue();
            synchronized (b) {
                b.refill(b.capacity, b.windowMillis, now);
                if (b.tokens >= b.capacity) it.remove(); // full: a new bucket starts the same
            }
        }
    }

    /** Number of buckets kept. */
    public int size() {
        return buckets.size();
    }

    /** Drops every counter of the owner (the user was deleted). Idempotent. */
    public void forgetOwner(String owner) {
        String prefix = owner + '\u0000';
        buckets.keySet().removeIf(k -> k.startsWith(prefix));
    }
}
