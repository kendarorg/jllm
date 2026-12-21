package org.kendar.llm.cluster.redis;

import io.lettuce.core.ScriptOutputType;
import org.kendar.llm.cluster.LeaseLock;

import java.time.Duration;
import java.util.Optional;

/** {@link LeaseLock} on Redis: the key holds the owner, with a PX expiry; every change checks the owner in Lua. */
final class RedisLeaseLock implements LeaseLock {

    private static final char KIND = 'l';

    private static final String ACQUIRE = """
            local o = redis.call('GET', KEYS[1])
            if o == false or o == ARGV[1] then
              redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[2])
              return 1
            end
            return 0
            """;
    private static final String RENEW = """
            if redis.call('GET', KEYS[1]) == ARGV[1] then
              redis.call('PEXPIRE', KEYS[1], ARGV[2])
              return 1
            end
            return 0
            """;
    private static final String RELEASE = """
            if redis.call('GET', KEYS[1]) == ARGV[1] then
              redis.call('DEL', KEYS[1])
              return 1
            end
            return 0
            """;

    private final RedisBackend redis;

    RedisLeaseLock(RedisBackend redis) {
        this.redis = redis;
    }

    private boolean run(String script, String name, String... args) {
        Long r = redis.call(c -> c.eval(script, ScriptOutputType.INTEGER, new String[]{redis.key(KIND, name)}, args));
        return r != null && r == 1;
    }

    @Override
    public boolean acquire(String name, String owner, Duration ttl) {
        return run(ACQUIRE, name, owner, Long.toString(RedisExpiringStore.millis(ttl)));
    }

    @Override
    public boolean renew(String name, String owner, Duration ttl) {
        return run(RENEW, name, owner, Long.toString(RedisExpiringStore.millis(ttl)));
    }

    @Override
    public boolean release(String name, String owner) {
        return run(RELEASE, name, owner);
    }

    @Override
    public Optional<String> owner(String name) {
        return Optional.ofNullable(redis.call(c -> c.get(redis.key(KIND, name))));
    }
}
