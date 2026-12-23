package org.kendar.llm.web.commons.limits;

import java.time.Duration;

/**
 * The counters behind {@link RateLimits}: token buckets per owner (a user id, an address) and key. A bucket holds
 * {@code limit} tokens and refills at {@code limit} per {@code window}; a call takes what it needs or is refused with
 * the seconds until it fits. The limit is passed with every call, so a changed limit applies at the next call.
 * {@link InMemoryRateLimiter} is the default: per node, cleared by a restart.
 */
public interface RateLimiter {

    /** The most buckets (and per-user tallies) kept in memory by the default implementation. */
    int MAX_BUCKETS = 50_000;

    /**
     * @param allowed    the call may go on
     * @param retryAfter seconds until the amount fits; 0 when allowed
     */
    record Result(boolean allowed, long retryAfter) {
        public static final Result OK = new Result(true, 0);
    }

    /**
     * Takes {@code amount} tokens when the bucket has them. A limit {@code <= 0} is no limit.
     *
     * @param limit  tokens per {@code window}
     * @param amount at least 1 for a count; more for bytes or milliseconds. More than the whole limit never fits
     */
    Result tryAcquire(String owner, String key, long limit, Duration window, double amount);

    /** Whether at least {@code amount} tokens are there, taking nothing. */
    Result peek(String owner, String key, long limit, Duration window, double amount);

    /** Takes {@code amount} tokens after the fact (a command that ran): the bucket may go into debt, up to one limit. */
    void charge(String owner, String key, long limit, Duration window, double amount);

    /** Tokens used now (limit minus tokens left, never below 0) and the seconds until the bucket is full again. */
    double[] used(String owner, String key, long limit, Duration window);

    /** Drops every counter of the owner (the user was deleted). Idempotent. */
    void forgetOwner(String owner);
}
