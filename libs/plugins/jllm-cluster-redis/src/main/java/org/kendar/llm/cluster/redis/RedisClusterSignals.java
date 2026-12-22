package org.kendar.llm.cluster.redis;

import io.lettuce.core.RedisException;
import io.lettuce.core.pubsub.RedisPubSubAdapter;
import io.lettuce.core.pubsub.StatefulRedisPubSubConnection;
import org.kendar.llm.cluster.ClusterSignals;
import org.kendar.llm.cluster.Subscription;
import org.kendar.llm.cluster.memory.MemoryClusterSignals;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * {@link ClusterSignals} on Redis pub/sub: channel {@code <prefix>g:<topic>}, message {@code <origin>\n<payload>}. One
 * pub/sub connection, opened in the background (retried every second until Redis answers; Lettuce subscribes again
 * after a reconnect). Listeners run on one thread of this class, in arrival order, never on the network thread.
 */
final class RedisClusterSignals implements ClusterSignals, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(RedisClusterSignals.class);
    private static final char KIND = 'g';

    private final RedisBackend redis;
    private final String nodeId;
    private final Map<String, List<Consumer<Signal>>> listeners = new ConcurrentHashMap<>();
    private final ExecutorService dispatch = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "jllm-cluster-signals");
        t.setDaemon(true);
        return t;
    });
    private final Object lock = new Object();
    private StatefulRedisPubSubConnection<String, String> pubsub;
    private final Thread connector;

    RedisClusterSignals(RedisBackend redis, String nodeId) {
        this.redis = redis;
        this.nodeId = nodeId;
        this.connector = Thread.ofVirtual().name("jllm-cluster-signals-connect").start(this::connect);
    }

    private void connect() {
        while (!redis.closed()) {
            StatefulRedisPubSubConnection<String, String> c = null;
            try {
                c = redis.newPubSub();
                c.addListener(new RedisPubSubAdapter<>() {
                    @Override
                    public void message(String channel, String message) {
                        received(channel, message);
                    }
                });
                synchronized (lock) {
                    pubsub = c;
                    String[] channels = listeners.keySet().stream().map(t -> redis.key(KIND, t)).toArray(String[]::new);
                    if (channels.length > 0) c.sync().subscribe(channels);
                }
                return;
            } catch (RedisException | IllegalStateException e) { // IllegalStateException: the client shut down meanwhile
                if (c != null) { // the connection opened but the subscribe failed: drop it, the next attempt opens another
                    synchronized (lock) {
                        if (pubsub == c) pubsub = null;
                    }
                    try {
                        c.close();
                    } catch (RuntimeException ignored) { // boundary: closing a half-open connection
                    }
                }
                if (redis.closed()) return;
                redis.error();
                log.debug("Signals not connected to Redis yet: {}", e.getMessage());
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private void received(String channel, String message) {
        String topic = redis.unkey(KIND, channel);
        int nl = message.indexOf('\n');
        Signal s = nl < 0 ? new Signal(topic, "", message) : new Signal(topic, message.substring(0, nl), message.substring(nl + 1));
        List<Consumer<Signal>> ls = listeners.get(topic);
        if (ls == null || ls.isEmpty()) return;
        try {
            dispatch.execute(() -> {
                for (Consumer<Signal> l : ls) MemoryClusterSignals.deliver(l, s);
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            // closed
        }
    }

    @Override
    public void publish(String topic, String payload) {
        redis.call(c -> c.publish(redis.key(KIND, topic), nodeId + "\n" + (payload == null ? "" : payload)));
    }

    @Override
    public Subscription subscribe(String topic, Consumer<Signal> listener) {
        List<Consumer<Signal>> list;
        synchronized (lock) {
            list = listeners.computeIfAbsent(topic, k -> new CopyOnWriteArrayList<>());
            boolean first = list.isEmpty();
            list.add(listener);
            if (first && pubsub != null && !trySubscribe(topic)) {
                Thread.ofPlatform().daemon().name("jllm-cluster-signals-retry").start(() -> retrySubscribe(topic));
            }
        }
        return () -> {
            synchronized (lock) {
                list.remove(listener);
            }
        };
    }

    /** Called holding the lock. Lettuce subscribes again to the channels it holds when the connection comes back. */
    private boolean trySubscribe(String topic) {
        try {
            pubsub.sync().subscribe(redis.key(KIND, topic));
            return true;
        } catch (RedisException e) {
            redis.error();
            log.warn("Signal topic {} not subscribed yet: {}", topic, e.getMessage());
            return false;
        }
    }

    private void retrySubscribe(String topic) {
        while (!redis.closed()) {
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            synchronized (lock) {
                if (!listeners.containsKey(topic) || trySubscribe(topic)) return;
            }
        }
    }

    /** Whether the pub/sub connection is open (tests wait for it before publishing). */
    boolean connected() {
        synchronized (lock) {
            return pubsub != null && pubsub.isOpen();
        }
    }

    @Override
    public void close() {
        connector.interrupt();
        dispatch.shutdownNow();
        synchronized (lock) {
            if (pubsub != null) pubsub.close();
        }
    }
}
