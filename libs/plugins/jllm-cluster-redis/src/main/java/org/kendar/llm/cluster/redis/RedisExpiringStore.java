package org.kendar.llm.cluster.redis;

import io.lettuce.core.SetArgs;
import org.kendar.llm.cluster.ExpiringStore;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/** {@link ExpiringStore} on Redis strings with a PX expiry; {@link #take} is GETDEL (Redis 6.2 or later). */
final class RedisExpiringStore implements ExpiringStore {

    private static final char KIND = 'e';
    private final RedisBackend redis;

    RedisExpiringStore(RedisBackend redis) {
        this.redis = redis;
    }

    static long millis(Duration ttl) {
        if (ttl == null || ttl.isNegative() || ttl.isZero()) throw new IllegalArgumentException("A time to live must be positive");
        return Math.max(1, ttl.toMillis());
    }

    @Override
    public void put(String key, String value, Duration ttl) {
        long ms = millis(ttl);
        redis.call(c -> c.set(redis.key(KIND, key), value, SetArgs.Builder.px(ms)));
    }

    @Override
    public boolean putIfAbsent(String key, String value, Duration ttl) {
        long ms = millis(ttl);
        return "OK".equals(redis.call(c -> c.set(redis.key(KIND, key), value, SetArgs.Builder.nx().px(ms))));
    }

    @Override
    public Optional<String> get(String key) {
        return Optional.ofNullable(redis.call(c -> c.get(redis.key(KIND, key))));
    }

    @Override
    public Optional<String> take(String key) {
        return Optional.ofNullable(redis.call(c -> c.getdel(redis.key(KIND, key))));
    }

    @Override
    public boolean remove(String key) {
        Long n = redis.call(c -> c.del(redis.key(KIND, key)));
        return n != null && n > 0;
    }

    @Override
    public Optional<Duration> ttl(String key) {
        Long ms = redis.call(c -> c.pttl(redis.key(KIND, key)));
        return ms == null || ms < 0 ? Optional.empty() : Optional.of(Duration.ofMillis(ms));
    }

    @Override
    public List<String> keys(String prefix, int max) {
        return redis.scan(redis.key(KIND, prefix), max).stream().map(k -> redis.unkey(KIND, k)).toList();
    }

    @Override
    public int removePrefix(String prefix) {
        return redis.unlinkPrefix(redis.key(KIND, prefix));
    }
}
