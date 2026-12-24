package org.kendar.llm.cluster.redis.spring;

import org.kendar.llm.cluster.Cluster;
import org.kendar.llm.cluster.redis.RedisClusterConfig;
import org.kendar.llm.cluster.redis.RedisClusters;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

import java.time.Duration;

/**
 * With this starter on the class path and {@code jllm.cluster=redis}, the {@link Cluster} of the web application is
 * Redis: sign-in handshakes, sign-in locks, rate limits, sweep leaders and settings signals are shared by every node.
 * Runs before the web starter, whose in-memory cluster then does not apply.
 * <p>
 * Settings: {@code jllm.cluster.redis.url} ({@code redis://host:6379/0}, {@code rediss://} for TLS),
 * {@code jllm.cluster.redis.password}, {@code jllm.cluster.redis.prefix} (default {@code jllm:}),
 * {@code jllm.cluster.redis.timeout-ms} (default 2000), {@code jllm.cluster.node-id} (default: the host name;
 * stable across restarts and unique among the live nodes). The store must be SQL ({@code jllm.store=sql}): the file store is one node's disk.
 */
@AutoConfiguration(beforeName = "org.kendar.llm.web.spring.JllmWebAutoConfiguration")
@ConditionalOnProperty(name = "jllm.cluster", havingValue = "redis")
public class JllmClusterRedisAutoConfiguration {

    @Bean(destroyMethod = "close")
    public Cluster jllmCluster(Environment env) {
        String store = env.getProperty("jllm.store", "sql").strip();
        if (!"sql".equals(store)) {
            throw new IllegalStateException("jllm.cluster=redis needs jllm.store=sql (it is '" + store
                    + "'): the file store is the disk of one node and cannot be shared");
        }
        long timeout = env.getProperty("jllm.cluster.redis.timeout-ms", Long.class, 2000L);
        RedisClusterConfig config = new RedisClusterConfig(env.getProperty("jllm.cluster.redis.url"),
                env.getProperty("jllm.cluster.redis.password"), env.getProperty("jllm.cluster.redis.prefix"),
                Duration.ofMillis(Math.max(1, timeout)));
        String node = env.getProperty("jllm.cluster.node-id");
        return RedisClusters.open(config, node == null || node.isBlank() ? Cluster.defaultNodeId() : node.strip());
    }
}
