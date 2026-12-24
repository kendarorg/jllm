package org.kendar.llm.cluster.redis;

import io.lettuce.core.Limit;
import io.lettuce.core.Range;
import io.lettuce.core.RedisException;
import io.lettuce.core.StreamMessage;
import io.lettuce.core.XAddArgs;
import io.lettuce.core.XReadArgs;
import io.lettuce.core.api.StatefulRedisConnection;
import org.kendar.llm.cluster.ClusterEvents;
import org.kendar.llm.cluster.Subscription;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * {@link ClusterEvents} on Redis Streams: key {@code <prefix>s:<stream>}, field {@code p}, trimmed to about
 * {@link #MAX_LENGTH}, expiring {@code retention} after the last append. A subscription reads with a blocking XREAD on
 * a connection of its own, on a virtual thread; while Redis is down it retries every second from the last id it
 * delivered, so nothing kept is missed.
 */
final class RedisClusterEvents implements ClusterEvents {

    private static final Logger log = LoggerFactory.getLogger(RedisClusterEvents.class);
    private static final char KIND = 's';
    private static final String FIELD = "p";
    private static final long BLOCK_MILLIS = 500;

    private final RedisBackend redis;

    RedisClusterEvents(RedisBackend redis) {
        this.redis = redis;
    }

    @Override
    public String append(String stream, String payload, Duration retention) {
        long ms = RedisExpiringStore.millis(retention);
        String key = redis.key(KIND, stream);
        return redis.call(c -> {
            String id = c.xadd(key, XAddArgs.Builder.maxlen(MAX_LENGTH).approximateTrimming(), Map.of(FIELD, payload));
            c.pexpire(key, ms);
            return id;
        });
    }

    @Override
    public List<Event> read(String stream, String afterId, int max) {
        String key = redis.key(KIND, stream);
        return redis.call(c -> {
            Range<String> range = afterId == null ? Range.unbounded()
                    : Range.from(Range.Boundary.including(afterId), Range.Boundary.unbounded());
            List<StreamMessage<String, String>> got = c.xrange(key, range, Limit.from(afterId == null ? max : max + 1L));
            List<Event> out = new ArrayList<>();
            for (StreamMessage<String, String> m : got) {
                if (m.getId().equals(afterId)) continue; // the range includes its start
                if (out.size() >= max) break;
                out.add(new Event(m.getId(), m.getBody().get(FIELD)));
            }
            return out;
        });
    }

    @Override
    public Optional<Event> last(String stream) {
        String key = redis.key(KIND, stream);
        return redis.call(c -> {
            List<StreamMessage<String, String>> got = c.xrevrange(key, Range.unbounded(), Limit.from(1));
            return got.isEmpty() ? Optional.<Event>empty()
                    : Optional.of(new Event(got.get(0).getId(), got.get(0).getBody().get(FIELD)));
        });
    }

    @Override
    public Subscription subscribe(String stream, String afterId, Consumer<Event> listener) {
        String key = redis.key(KIND, stream);
        Reader r = new Reader(key, stream, afterId, listener);
        r.thread = Thread.ofVirtual().name("jllm-cluster-events").start(r::run);
        return r;
    }

    @Override
    public boolean delete(String stream) {
        Long n = redis.call(c -> c.del(redis.key(KIND, stream)));
        return n != null && n > 0;
    }

    private final class Reader implements Subscription {
        private final String key;
        private final String stream;
        private final Consumer<Event> listener;
        private volatile String cursor;
        private volatile boolean closed;
        private volatile Thread thread;
        private StatefulRedisConnection<String, String> conn;

        Reader(String key, String stream, String afterId, Consumer<Event> listener) {
            this.key = key;
            this.stream = stream;
            this.listener = listener;
            // only new events: the last id now, read at once (before the caller appends anything)
            this.cursor = afterId != null ? afterId : lastId();
        }

        private String lastId() {
            List<StreamMessage<String, String>> last = redis.call(c -> c.xrevrange(key, Range.unbounded(), Limit.from(1)));
            return last.isEmpty() ? "0-0" : last.get(0).getId();
        }

        void run() {
            while (!closed && !redis.closed()) {
                try {
                    if (conn == null) conn = redis.newConnection();
                    List<StreamMessage<String, String>> got = conn.sync().xread(
                            XReadArgs.Builder.block(BLOCK_MILLIS).count(100), XReadArgs.StreamOffset.from(key, cursor));
                    for (StreamMessage<String, String> m : got) {
                        if (closed) break;
                        cursor = m.getId();
                        try {
                            listener.accept(new Event(m.getId(), m.getBody().get(FIELD)));
                        } catch (RuntimeException e) { // boundary: the reader goes on
                            log.warn("Listener of event stream {} failed: {}", stream, e.toString());
                        }
                    }
                } catch (RedisException | IllegalStateException e) { // IllegalStateException: the client shut down meanwhile
                    if (closed || redis.closed()) break;
                    redis.error();
                    log.debug("Event stream {} not read: {}", stream, e.getMessage());
                    closeConnection();
                    try {
                        Thread.sleep(1000);
                    } catch (InterruptedException ie) {
                        break;
                    }
                }
            }
            closeConnection();
        }

        private void closeConnection() {
            StatefulRedisConnection<String, String> c = conn;
            conn = null;
            if (c != null) {
                try {
                    c.close();
                } catch (RedisException e) {
                    // closing anyway
                }
            }
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}
