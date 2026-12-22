package org.kendar.llm.web.commons.auth;

import org.kendar.llm.cluster.Cluster;
import org.kendar.llm.cluster.ClusterUnavailableException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * The {@link LoginThrottle} of a cluster: the attempts of a key are a shared counter whose window starts with its first
 * attempt, a lock is a shared key that expires with the lock. A lock set on one node holds on every node, and the
 * administrator's unlock reaches them all. Times are the backend's.
 * <p>
 * Fails closed: while the backend is down, every attempt is refused for {@link #UNAVAILABLE_SECONDS} and every key reads
 * as locked; a sign-in is never let through unchecked.
 */
public final class SharedLoginThrottle implements LoginThrottle {

    private static final Logger log = LoggerFactory.getLogger(SharedLoginThrottle.class);
    /** The seconds an attempt is refused while the cluster backend is down. */
    public static final long UNAVAILABLE_SECONDS = 30;
    private static final String ATTEMPTS = "throttle:a:";
    private static final String LOCKS = "throttle:l:";

    private final Cluster cluster;

    public SharedLoginThrottle(Cluster cluster) {
        this.cluster = cluster;
    }

    private static long seconds(Duration d) {
        return Math.max(1, (d.toMillis() + 999) / 1000);
    }

    private long closed(String what, ClusterUnavailableException e) {
        log.warn("Sign-in refused ({}): the cluster backend is unavailable: {}", what, e.getMessage());
        return UNAVAILABLE_SECONDS;
    }

    @Override
    public long begin(String key) {
        try {
            Optional<Duration> lock = cluster.expiring().ttl(LOCKS + key);
            if (lock.isPresent()) return seconds(lock.get());
            Duration window = LoginThrottle.window(key);
            long n = cluster.counters().add(ATTEMPTS + key, 1, window);
            if (n > LoginThrottle.max(key)) {
                // exhausted and not locked yet: attempts in flight use them up; refuse until one of them reports
                cluster.counters().add(ATTEMPTS + key, -1, window);
                return 1;
            }
            return 0;
        } catch (ClusterUnavailableException e) {
            return closed("begin", e);
        }
    }

    @Override
    public void failure(String key) {
        try {
            if (cluster.counters().get(ATTEMPTS + key) < LoginThrottle.max(key)) return;
            cluster.expiring().put(LOCKS + key, "1", LoginThrottle.window(key));
            cluster.counters().remove(ATTEMPTS + key); // the next window starts when the lock ends
        } catch (ClusterUnavailableException e) {
            closed("failure", e); // the attempt was counted already; while down every attempt is refused anyway
        }
    }

    @Override
    public void success(String key) {
        if (!key.startsWith(USER_PREFIX)) return;
        try {
            cluster.counters().remove(ATTEMPTS + key);
        } catch (ClusterUnavailableException e) {
            log.warn("Sign-in attempts of a login not cleared: the cluster backend is unavailable: {}", e.getMessage());
        }
    }

    @Override
    public long lockedFor(String key) {
        try {
            return cluster.expiring().ttl(LOCKS + key).map(SharedLoginThrottle::seconds).orElse(0L);
        } catch (ClusterUnavailableException e) {
            return closed("lockedFor", e);
        }
    }

    @Override
    public long lockedForUser(String id) {
        try {
            String prefix = LOCKS + LoginThrottle.userKey(id, "");
            List<String> keys = cluster.expiring().keys(prefix, 10_000);
            long max = 0;
            for (String k : keys) {
                max = Math.max(max, cluster.expiring().ttl(k).map(SharedLoginThrottle::seconds).orElse(0L));
            }
            return max;
        } catch (ClusterUnavailableException e) {
            return closed("lockedForUser", e);
        }
    }

    @Override
    public boolean resetUser(String id) {
        String user = LoginThrottle.userKey(id, "");
        int locks = cluster.expiring().removePrefix(LOCKS + user);
        int attempts = cluster.counters().removePrefix(ATTEMPTS + user);
        return locks + attempts > 0;
    }

    @Override
    public boolean reset(String key) {
        boolean lock = cluster.expiring().remove(LOCKS + key);
        boolean attempts = cluster.counters().remove(ATTEMPTS + key);
        return lock || attempts;
    }
}
