package org.kendar.llm.web.commons.limits;

import org.kendar.llm.cluster.Cluster;
import org.kendar.llm.cluster.ClusterUnavailableException;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * The {@link UsageLedger} of a cluster: the counts are the cluster's, so the admin usage view is the same from every
 * node. A user's counts are kept {@link #KEEP} after their first count, then start again. Fails open: while the backend
 * is down nothing is counted and nothing is shown (counted by {@link Cluster#failOpen}); every refusal is audited.
 */
public final class SharedUsageLedger implements UsageLedger {

    /** How long the counts of a user are kept, from their first count. */
    public static final Duration KEEP = Duration.ofDays(30);
    private static final String USED_KEY = "usage:u:";
    private static final String HITS = "usage:h:";
    private static final String LAST = "usage:hl:";
    private static final String INDEX = "usage:hu:";
    private static final String AUDITED = "usage:a:";
    private static final char SEP = '\u0000';

    private final Cluster cluster;

    public SharedUsageLedger(Cluster cluster) {
        this.cluster = cluster;
    }

    @Override
    public void count(String userId, String what, long amount) {
        if (userId == null || amount <= 0) return;
        try {
            cluster.counters().add(USED_KEY + userId + SEP + what, amount, KEEP);
        } catch (ClusterUnavailableException e) {
            cluster.failOpen("Usage count", e);
        }
    }

    @Override
    public Map<String, Long> usedOf(String userId) {
        Map<String, Long> m = new LinkedHashMap<>();
        for (String k : USED) {
            long v = 0;
            if (userId != null) {
                try {
                    v = cluster.counters().get(USED_KEY + userId + SEP + k);
                } catch (ClusterUnavailableException e) {
                    cluster.failOpen("Usage read", e);
                }
            }
            m.put(k, v);
        }
        return m;
    }

    @Override
    public void hit(String owner, String key) {
        try {
            cluster.counters().add(HITS + owner + SEP + "total", 1, KEEP);
            cluster.counters().add(HITS + owner + SEP + "k:" + key, 1, KEEP);
            cluster.expiring().put(LAST + owner, Instant.now().toString(), KEEP);
            cluster.expiring().putIfAbsent(INDEX + owner, "1", KEEP);
        } catch (ClusterUnavailableException e) {
            cluster.failOpen("Limit hit count", e);
        }
    }

    @Override
    public Map<String, Object> hitsOf(String userId) {
        Map<String, Object> m = new LinkedHashMap<>();
        Map<String, Long> by = new TreeMap<>();
        long total = 0;
        String last = null;
        if (userId != null) {
            try {
                total = cluster.counters().get(HITS + userId + SEP + "total");
                last = cluster.expiring().get(LAST + userId).orElse(null);
                for (String k : RoleLimits.KEYS) {
                    long v = cluster.counters().get(HITS + userId + SEP + "k:" + k);
                    if (v > 0) by.put(k, v);
                }
            } catch (ClusterUnavailableException e) {
                cluster.failOpen("Limit hit read", e);
            }
        }
        m.put("total", total);
        m.put("last", last);
        m.put("byKey", by);
        return m;
    }

    @Override
    public Map<String, Long> hitTotals() {
        Map<String, Long> m = new TreeMap<>();
        try {
            for (String k : cluster.expiring().keys(INDEX, RateLimiter.MAX_BUCKETS)) {
                String user = k.substring(INDEX.length());
                long v = cluster.counters().get(HITS + user + SEP + "total");
                if (v > 0) m.put(user, v);
            }
        } catch (ClusterUnavailableException e) {
            cluster.failOpen("Limit hit list", e);
        }
        return m;
    }

    @Override
    public boolean firstInWindow(String owner, String key, Duration window) {
        try {
            return cluster.expiring().putIfAbsent(AUDITED + owner + SEP + key, "1", window);
        } catch (ClusterUnavailableException e) {
            return true; // audit rather than miss one
        }
    }

    @Override
    public void forget(String userId) {
        if (userId == null) return;
        cluster.counters().removePrefix(USED_KEY + userId + SEP);
        cluster.counters().removePrefix(HITS + userId + SEP);
        cluster.expiring().remove(LAST + userId);
        cluster.expiring().remove(INDEX + userId);
        cluster.expiring().removePrefix(AUDITED + userId + SEP);
    }
}
