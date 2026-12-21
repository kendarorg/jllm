package org.kendar.llm.cluster.redis;

import io.lettuce.core.ScriptOutputType;
import org.kendar.llm.cluster.SharedCounters;

import java.time.Duration;
import java.util.List;

/**
 * {@link SharedCounters} on Redis: a counter is an integer key (INCRBY, expiry set by its first add), a bucket a hash
 * updated by one Lua script on the server's clock ({@code TIME}), the same arithmetic as
 * {@link org.kendar.llm.cluster.TokenBucket}.
 */
final class RedisSharedCounters implements SharedCounters {

    private static final char COUNTER = 'c';
    private static final char BUCKET = 'b';

    private static final String ADD = """
            local v = redis.call('INCRBY', KEYS[1], ARGV[1])
            if redis.call('PTTL', KEYS[1]) < 0 then redis.call('PEXPIRE', KEYS[1], ARGV[2]) end
            return v
            """;

    // ARGV: op, capacity, window (microseconds), amount. Returns {allowed, tokens, retryAfterSeconds}.
    private static final String BUCKET_SCRIPT = """
            local op = ARGV[1]
            local cap = tonumber(ARGV[2])
            local win = tonumber(ARGV[3])
            local amount = tonumber(ARGV[4])
            local t = redis.call('TIME')
            local now = tonumber(t[1]) * 1000000 + tonumber(t[2])
            local s = redis.call('HMGET', KEYS[1], 't', 'l', 'c', 'w')
            local tokens, last, c, w
            if s[1] == false or s[2] == false or s[3] == false or s[4] == false then
              tokens = cap; last = now; c = cap; w = win
            else
              tokens = tonumber(s[1]); last = tonumber(s[2]); c = tonumber(s[3]); w = tonumber(s[4])
            end
            if cap ~= c or win ~= w then
              if cap > c then tokens = tokens + (cap - c) end
              c = cap; w = win
              if tokens > c then tokens = c end
            end
            if now > last then
              tokens = math.min(c, tokens + (now - last) * (c / w))
              last = now
            end
            local allowed = 0
            if op == 'TAKE' then
              if tokens >= amount then tokens = tokens - amount; allowed = 1 end
            elseif op == 'PEEK' then
              if tokens >= amount then allowed = 1 end
            else
              tokens = math.max(-c, tokens - amount); allowed = 1
            end
            redis.call('HSET', KEYS[1], 't', string.format('%.6f', tokens), 'l', string.format('%.0f', last),
              'c', string.format('%.0f', c), 'w', string.format('%.0f', w))
            redis.call('PEXPIRE', KEYS[1], math.max(1, math.floor(2 * w / 1000)))
            local retry = 0
            if allowed == 0 then
              local ws = w / 1000000
              if amount > c then retry = math.max(1, math.floor(ws))
              else retry = math.max(1, math.ceil((amount - tokens) / (c / ws))) end
            end
            return {allowed, string.format('%.6f', tokens), retry}
            """;

    private final RedisBackend redis;

    RedisSharedCounters(RedisBackend redis) {
        this.redis = redis;
    }

    @Override
    public long add(String key, long delta, Duration ttl) {
        long ms = RedisExpiringStore.millis(ttl);
        Long v = redis.call(c -> c.eval(ADD, ScriptOutputType.INTEGER, new String[]{redis.key(COUNTER, key)},
                Long.toString(delta), Long.toString(ms)));
        return v == null ? 0 : v;
    }

    @Override
    public long get(String key) {
        String v = redis.call(c -> c.get(redis.key(COUNTER, key)));
        return v == null ? 0 : Long.parseLong(v);
    }

    @Override
    public boolean remove(String key) {
        Long n = redis.call(c -> c.del(redis.key(COUNTER, key), redis.key(BUCKET, key)));
        return n != null && n > 0;
    }

    @Override
    public int removePrefix(String prefix) {
        return redis.unlinkPrefix(redis.key(COUNTER, prefix)) + redis.unlinkPrefix(redis.key(BUCKET, prefix));
    }

    @Override
    public Bucket bucket(String key, BucketOp op, long capacity, Duration window, double amount) {
        if (capacity <= 0) return new Bucket(true, 0, 0);
        long windowMicros = Math.max(1000, window.toNanos() / 1000);
        List<Object> r = redis.call(c -> c.eval(BUCKET_SCRIPT, ScriptOutputType.MULTI,
                new String[]{redis.key(BUCKET, key)}, op.name(), Long.toString(capacity), Long.toString(windowMicros),
                Double.toString(amount)));
        boolean allowed = ((Number) r.get(0)).longValue() == 1;
        double tokens = Double.parseDouble(String.valueOf(r.get(1)));
        long retry = ((Number) r.get(2)).longValue();
        return new Bucket(allowed, tokens, retry);
    }
}
