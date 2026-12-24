package org.kendar.llm.cluster.redis;

import java.time.Duration;

/**
 * Where the Redis server is and how keys are named.
 *
 * @param url      {@code redis://host:6379/0} or {@code rediss://} (TLS); a password may be in the URL
 * @param password the password when not in the URL; null = none or in the URL
 * @param prefix   prepended to every key and channel, so several deployments can share one server (default {@code jllm:})
 * @param timeout  of one command (default 2 s); a slower answer counts as the server being unavailable
 */
public record RedisClusterConfig(String url, String password, String prefix, Duration timeout) {

    public static final String DEFAULT_PREFIX = "jllm:";
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(2);

    public RedisClusterConfig {
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("jllm.cluster.redis.url is required with jllm.cluster=redis");
        }
        url = url.strip();
        if (!url.startsWith("redis://") && !url.startsWith("rediss://")) {
            throw new IllegalArgumentException("jllm.cluster.redis.url must start with redis:// or rediss://");
        }
        if (password != null && password.isBlank()) password = null;
        if (prefix == null || prefix.isBlank()) prefix = DEFAULT_PREFIX;
        if (timeout == null || timeout.isNegative() || timeout.isZero()) timeout = DEFAULT_TIMEOUT;
    }

    /** The URL without its password, for logs. */
    public String safeUrl() {
        return url.replaceAll("//[^@/]*@", "//***@");
    }
}
