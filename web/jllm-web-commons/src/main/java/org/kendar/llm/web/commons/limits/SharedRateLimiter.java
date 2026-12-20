package org.kendar.llm.web.commons.limits;

import org.kendar.llm.cluster.Cluster;
import org.kendar.llm.cluster.ClusterUnavailableException;
import org.kendar.llm.cluster.SharedCounters;

import java.time.Duration;

/**
 * The {@link RateLimiter} of a cluster: the token buckets are the cluster's ({@link SharedCounters#bucket}), so a user
 * gets the limit once over every node, not once per node. Same arithmetic as {@link InMemoryRateLimiter}, on the
 * backend's clock.
 * <p>
 * Fails open: while the backend is down a call is let through (and a usage read shows nothing used), counted by
 * {@link Cluster#failOpen} and logged; a limit is a cost guard, not a security boundary.
 */
public final class SharedRateLimiter implements RateLimiter {

    private static final String PREFIX = "rate:";
    private final Cluster cluster;

    public SharedRateLimiter(Cluster cluster) {
        this.cluster = cluster;
    }

    private static String key(String owner, String key) {
        return PREFIX + owner + '\u0000' + key;
    }

    private SharedCounters.Bucket call(String owner, String key, SharedCounters.BucketOp op, long limit, Duration window,
                                       double amount) {
        try {
            return cluster.counters().bucket(key(owner, key), op, limit, Duration.ofMillis(Math.max(1, window.toMillis())), amount);
        } catch (ClusterUnavailableException e) {
            cluster.failOpen("Rate limit " + key, e);
            return null;
        }
    }

    @Override
    public Result tryAcquire(String owner, String key, long limit, Duration window, double amount) {
        if (limit <= 0) return Result.OK;
        SharedCounters.Bucket b = call(owner, key, SharedCounters.BucketOp.TAKE, limit, window, amount);
        return b == null || b.allowed() ? Result.OK : new Result(false, b.retryAfterSeconds());
    }

    @Override
    public Result peek(String owner, String key, long limit, Duration window, double amount) {
        if (limit <= 0) return Result.OK;
        SharedCounters.Bucket b = call(owner, key, SharedCounters.BucketOp.PEEK, limit, window, amount);
        return b == null || b.allowed() ? Result.OK : new Result(false, b.retryAfterSeconds());
    }

    @Override
    public void charge(String owner, String key, long limit, Duration window, double amount) {
        if (limit <= 0 || amount <= 0) return;
        call(owner, key, SharedCounters.BucketOp.CHARGE, limit, window, amount);
    }

    @Override
    public double[] used(String owner, String key, long limit, Duration window) {
        if (limit <= 0) return new double[]{0, 0};
        SharedCounters.Bucket b = call(owner, key, SharedCounters.BucketOp.PEEK, limit, window, 0);
        if (b == null) return new double[]{0, 0};
        double used = Math.max(0, limit - b.tokens());
        double perSecond = (double) limit / (Math.max(1, window.toMillis()) / 1000.0);
        return new double[]{used, Math.ceil(used / perSecond)};
    }

    @Override
    public void forgetOwner(String owner) {
        cluster.counters().removePrefix(PREFIX + owner + '\u0000');
    }
}
