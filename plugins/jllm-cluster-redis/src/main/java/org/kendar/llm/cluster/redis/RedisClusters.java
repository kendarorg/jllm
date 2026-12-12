package org.kendar.llm.cluster.redis;

import org.kendar.llm.cluster.Cluster;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Builds the {@link Cluster} of a node over Redis. Nothing is read at build time: the node starts while Redis is down,
 * every port throws {@link org.kendar.llm.cluster.ClusterUnavailableException} until it answers, and the readiness
 * probe ({@link Cluster#ping}) reports it. Needs Redis 6.2 or later (GETDEL, exclusive stream ranges).
 */
public final class RedisClusters {

    /** The backend name of {@link Cluster#backend()}. */
    public static final String REDIS = "redis";
    private static final Logger log = LoggerFactory.getLogger(RedisClusters.class);

    private RedisClusters() {
    }

    public static Cluster open(RedisClusterConfig config, String nodeId) {
        RedisBackend redis = new RedisBackend(config);
        RedisClusterSignals signals = new RedisClusterSignals(redis, nodeId);
        log.info("Cluster backend redis at {} (prefix {}), node {}", config.safeUrl(), config.prefix(), nodeId);
        return new Cluster(nodeId, REDIS, new RedisExpiringStore(redis), new RedisSharedCounters(redis),
                new RedisLeaseLock(redis), new RedisClusterEvents(redis), signals, redis::ping, redis::errors, () -> {
            signals.close();
            redis.close();
        });
    }
}
