package org.kendar.llm.cluster.redis;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisCommandExecutionException;
import io.lettuce.core.RedisException;
import io.lettuce.core.RedisURI;
import io.lettuce.core.TimeoutOptions;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import io.lettuce.core.pubsub.StatefulRedisPubSubConnection;
import org.kendar.llm.cluster.ClusterUnavailableException;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * The client and the shared command connection; every port calls Redis through {@link #call}, which turns a failure to
 * reach the server into {@link ClusterUnavailableException}. Connects lazily: a node starts while Redis is down and
 * connects at the first call that finds it up (at most one attempt a second). While disconnected, commands are refused
 * at once instead of queued.
 */
final class RedisBackend implements AutoCloseable {

    private static final long RETRY_MILLIS = 1000;

    private final RedisClient client;
    private final String prefix;
    private final RedisClusterConfig config;
    private StatefulRedisConnection<String, String> connection;
    private long nextAttempt;
    private volatile boolean closed;
    private final java.util.concurrent.atomic.AtomicLong errors = new java.util.concurrent.atomic.AtomicLong();

    RedisBackend(RedisClusterConfig config) {
        this.config = config;
        RedisURI uri = RedisURI.create(config.url());
        if (config.password() != null) uri.setPassword(config.password().toCharArray());
        uri.setTimeout(config.timeout());
        this.client = RedisClient.create(uri);
        client.setOptions(ClientOptions.builder()
                .autoReconnect(true)
                .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
                .timeoutOptions(TimeoutOptions.enabled(config.timeout()))
                .build());
        this.prefix = config.prefix();
    }

    RedisClusterConfig config() {
        return config;
    }

    /** {@code <prefix><kind>:<key>}: every port has its own kind, so their keys never meet. */
    String key(char kind, String key) {
        return prefix + kind + ':' + key;
    }

    /** The key without {@code <prefix><kind>:}. */
    String unkey(char kind, String full) {
        return full.substring(prefix.length() + 2);
    }

    <T> T call(Function<RedisCommands<String, String>, T> f) {
        try {
            return f.apply(commands());
        } catch (RedisCommandExecutionException e) {
            throw new IllegalStateException("Redis refused a command: " + e.getMessage(), e);
        } catch (RedisException e) {
            throw unavailable(e);
        }
    }

    private ClusterUnavailableException unavailable(RuntimeException e) {
        return unavailable("Redis is unavailable: " + e.getMessage(), e);
    }

    private ClusterUnavailableException unavailable(String message, RuntimeException cause) {
        errors.incrementAndGet();
        return new ClusterUnavailableException(message, cause);
    }

    /** A failure to reach Redis outside {@link #call} (the stream readers, the signal subscriber). */
    void error() {
        errors.incrementAndGet();
    }

    /** Calls and connection attempts that did not reach Redis since the start. */
    long errors() {
        return errors.get();
    }

    private synchronized RedisCommands<String, String> commands() {
        if (closed) throw new ClusterUnavailableException("The Redis client is closed", null);
        if (connection == null) {
            long now = System.currentTimeMillis();
            if (now < nextAttempt) throw unavailable("Redis is unavailable: not connected", null);
            try {
                connection = client.connect();
            } catch (RedisException e) {
                nextAttempt = now + RETRY_MILLIS;
                throw unavailable(e);
            }
        }
        return connection.sync();
    }

    /** A connection of its own (a blocking stream reader). @throws RedisException when the server cannot be reached */
    StatefulRedisConnection<String, String> newConnection() {
        return client.connect();
    }

    /** @throws RedisException when the server cannot be reached */
    StatefulRedisPubSubConnection<String, String> newPubSub() {
        return client.connectPubSub();
    }

    boolean closed() {
        return closed;
    }

    /** Every key starting with {@code full} (already prefixed), by SCAN. */
    List<String> scan(String full, int max) {
        return call(c -> {
            List<String> out = new ArrayList<>();
            io.lettuce.core.ScanArgs args = io.lettuce.core.ScanArgs.Builder.matches(glob(full) + "*").limit(500);
            io.lettuce.core.KeyScanCursor<String> cursor = c.scan(args);
            while (true) {
                for (String k : cursor.getKeys()) {
                    if (out.size() >= max) return out;
                    out.add(k);
                }
                if (cursor.isFinished()) return out;
                cursor = c.scan(cursor, args);
            }
        });
    }

    /** Removes every key starting with {@code full} (already prefixed). @return how many */
    int unlinkPrefix(String full) {
        int n = 0;
        while (true) {
            List<String> keys = scan(full, 1000);
            if (keys.isEmpty()) return n;
            Long removed = call(c -> c.unlink(keys.toArray(String[]::new)));
            n += removed == null ? 0 : removed.intValue();
            if (keys.size() < 1000) return n;
        }
    }

    /** The text as a literal glob pattern of SCAN MATCH. */
    static String glob(String s) {
        StringBuilder b = new StringBuilder(s.length() + 8);
        for (char ch : s.toCharArray()) {
            if (ch == '*' || ch == '?' || ch == '[' || ch == ']' || ch == '\\') b.append('\\');
            b.append(ch);
        }
        return b.toString();
    }

    void ping() {
        call(RedisCommands::ping);
    }

    @Override
    public void close() {
        closed = true;
        synchronized (this) {
            if (connection != null) connection.close();
        }
        client.shutdown();
    }
}
