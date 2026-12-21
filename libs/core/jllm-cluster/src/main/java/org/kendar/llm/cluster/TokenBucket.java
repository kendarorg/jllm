package org.kendar.llm.cluster;

/**
 * The arithmetic of a {@link SharedCounters#bucket} call, shared by the backends so they answer the same: the Redis
 * backend runs the same steps in a Lua script. Times in microseconds of the backend's clock.
 */
public final class TokenBucket {

    /** The state of a bucket. */
    public static final class State {
        public double tokens;
        public long lastMicros;
        public long capacity;
        public long windowMicros;

        public State(double tokens, long lastMicros, long capacity, long windowMicros) {
            this.tokens = tokens;
            this.lastMicros = lastMicros;
            this.capacity = capacity;
            this.windowMicros = windowMicros;
        }
    }

    private TokenBucket() {
    }

    /** A new, full bucket. */
    public static State full(long capacity, long windowMicros, long now) {
        return new State(capacity, now, capacity, windowMicros);
    }

    /**
     * Refills {@code s} up to {@code now} with the capacity and window of this call, then applies {@code op}.
     * {@code s} is changed in place.
     */
    public static SharedCounters.Bucket apply(State s, SharedCounters.BucketOp op, long capacity, long windowMicros,
                                              double amount, long now) {
        if (capacity != s.capacity || windowMicros != s.windowMicros) {
            if (capacity > s.capacity) s.tokens += capacity - s.capacity; // a raised limit applies at once
            s.capacity = capacity;
            s.windowMicros = windowMicros;
            if (s.tokens > s.capacity) s.tokens = s.capacity;
        }
        if (now > s.lastMicros) {
            double perMicro = (double) s.capacity / s.windowMicros;
            s.tokens = Math.min(s.capacity, s.tokens + (now - s.lastMicros) * perMicro);
            s.lastMicros = now;
        }
        switch (op) {
            case TAKE -> {
                if (s.tokens >= amount) {
                    s.tokens -= amount;
                    return new SharedCounters.Bucket(true, s.tokens, 0);
                }
                return new SharedCounters.Bucket(false, s.tokens, retry(s, amount));
            }
            case PEEK -> {
                return s.tokens >= amount ? new SharedCounters.Bucket(true, s.tokens, 0)
                        : new SharedCounters.Bucket(false, s.tokens, retry(s, amount));
            }
            case CHARGE -> {
                s.tokens = Math.max(-s.capacity, s.tokens - amount);
                return new SharedCounters.Bucket(true, s.tokens, 0);
            }
            default -> throw new IllegalArgumentException("Unknown bucket operation " + op);
        }
    }

    private static long retry(State s, double amount) {
        double windowSeconds = s.windowMicros / 1_000_000.0;
        if (amount > s.capacity) return Math.max(1, (long) windowSeconds);
        double perSecond = s.capacity / windowSeconds;
        return Math.max(1, (long) Math.ceil((amount - s.tokens) / perSecond));
    }
}
