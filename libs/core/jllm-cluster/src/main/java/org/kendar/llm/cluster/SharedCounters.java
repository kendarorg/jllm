package org.kendar.llm.cluster;

import java.time.Duration;

/**
 * Counters and token buckets shared by every node: sign-in attempts, per-role rate limits. Every call may throw
 * {@link ClusterUnavailableException} when the backend cannot be reached; the caller decides whether that fails open or
 * closed.
 */
public interface SharedCounters {

    /**
     * Adds {@code delta} (may be negative) to the counter, creating it at 0. The time to live starts with the creation
     * of the counter; later adds keep it, so a window of attempts ends {@code ttl} after its first attempt.
     *
     * @return the value after the add
     */
    long add(String key, long delta, Duration ttl);

    /** The value; 0 when the counter does not exist. */
    long get(String key);

    /** @return whether the counter (or bucket) existed */
    boolean remove(String key);

    /** Removes every counter and bucket whose key starts with {@code prefix}. @return how many */
    int removePrefix(String prefix);

    /** What a {@link #bucket} call does with the amount. */
    enum BucketOp {
        /** Takes the amount when the bucket has it; otherwise takes nothing. */
        TAKE,
        /** Takes nothing; says whether the amount is there. */
        PEEK,
        /** Takes the amount whatever is there: the bucket may go into debt, down to minus one capacity. */
        CHARGE
    }

    /**
     * @param allowed           the amount is (or was) there
     * @param tokens            tokens left after the call (negative when in debt)
     * @param retryAfterSeconds seconds until the amount fits; 0 when allowed
     */
    record Bucket(boolean allowed, double tokens, long retryAfterSeconds) {
    }

    /**
     * A token bucket: holds {@code capacity} tokens and refills {@code capacity} per {@code window}, continuously. The
     * capacity and window are given with every call: a raised capacity adds the difference at once, a lowered one clamps
     * the tokens. An amount larger than the capacity never fits (retry after one window). Times are the backend's, never
     * the caller's clock.
     */
    Bucket bucket(String key, BucketOp op, long capacity, Duration window, double amount);
}
