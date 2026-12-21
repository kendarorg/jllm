package org.kendar.llm.cluster;

import org.kendar.llm.cluster.memory.MemoryClusterEvents;
import org.kendar.llm.cluster.memory.MemoryClusterSignals;
import org.kendar.llm.cluster.memory.MemoryExpiringStore;
import org.kendar.llm.cluster.memory.MemoryLeaseLock;
import org.kendar.llm.cluster.memory.MemorySharedCounters;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * Several "nodes" in one JVM sharing one in-memory backend, as they would share Redis: {@link #node} gives each node
 * its {@link Cluster} (a shared one), every signal reaches every node. For the tests of the callers of the ports.
 */
public final class SharedTestBackend {

    /** A clock the test moves. */
    public static final class Moving extends Clock {
        private volatile Instant now = Instant.parse("2026-01-01T00:00:00Z");

        public void advance(Duration d) {
            now = now.plus(d);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    public final Clock clock;
    private final ExpiringStore expiring;
    private final SharedCounters counters;
    private final LeaseLock locks;
    private final ClusterEvents events;
    private final List<Listener> listeners = new CopyOnWriteArrayList<>();

    private record Listener(String topic, Consumer<ClusterSignals.Signal> consumer) {
    }

    /** On a {@link Moving} clock the test advances. */
    public SharedTestBackend() {
        this(new Moving());
    }

    public SharedTestBackend(Clock clock) {
        this.clock = clock;
        this.expiring = new MemoryExpiringStore(clock);
        this.counters = new MemorySharedCounters(clock);
        this.locks = new MemoryLeaseLock(clock);
        this.events = new MemoryClusterEvents(clock);
    }

    /** The moving clock; fails when the backend was built on another clock. */
    public Moving moving() {
        return (Moving) clock;
    }

    public Cluster node(String nodeId) {
        ClusterSignals signals = new ClusterSignals() {
            @Override
            public void publish(String topic, String payload) {
                var s = new Signal(topic, nodeId, payload);
                for (Listener l : listeners) if (l.topic().equals(topic)) MemoryClusterSignals.deliver(l.consumer(), s);
            }

            @Override
            public Subscription subscribe(String topic, Consumer<Signal> listener) {
                Listener l = new Listener(topic, listener);
                listeners.add(l);
                return () -> listeners.remove(l);
            }
        };
        return new Cluster(nodeId, "shared-test", expiring, counters, locks, events, signals, null, null, null);
    }

    /**
     * A shared cluster whose backend cannot be reached: every call fails with {@link ClusterUnavailableException},
     * except subscribing to signals (a client subscribes again once the backend is back).
     */
    public static Cluster down(String nodeId) {
        ClusterSignals signals = new ClusterSignals() {
            @Override
            public void publish(String topic, String payload) {
                throw new ClusterUnavailableException("down", null);
            }

            @Override
            public Subscription subscribe(String topic, Consumer<Signal> listener) {
                return () -> { };
            }
        };
        return new Cluster(nodeId, "down-test", failing(ExpiringStore.class), failing(SharedCounters.class),
                failing(LeaseLock.class), failing(ClusterEvents.class), signals, () -> {
            throw new ClusterUnavailableException("down", null);
        }, null, null);
    }

    /**
     * {@code node} as long as {@code cut} is false; while it is true every call fails with
     * {@link ClusterUnavailableException} and no signal is heard, as for a node that died or lost its backend (its
     * leases expire, the other nodes go on). The node's own connections are not closed.
     */
    public static Cluster cuttable(Cluster node, java.util.function.BooleanSupplier cut) {
        ClusterSignals signals = new ClusterSignals() {
            @Override
            public void publish(String topic, String payload) {
                if (cut.getAsBoolean()) throw new ClusterUnavailableException("cut", null);
                node.signals().publish(topic, payload);
            }

            @Override
            public Subscription subscribe(String topic, Consumer<Signal> listener) {
                return node.signals().subscribe(topic, s -> {
                    if (!cut.getAsBoolean()) listener.accept(s);
                });
            }
        };
        return new Cluster(node.nodeId(), node.backend(), guarded(ExpiringStore.class, node.expiring(), cut),
                guarded(SharedCounters.class, node.counters(), cut), guarded(LeaseLock.class, node.locks(), cut),
                guarded(ClusterEvents.class, node.events(), cut), signals, () -> {
            if (cut.getAsBoolean()) throw new ClusterUnavailableException("cut", null);
            node.ping();
        }, null, null);
    }

    private static <T> T guarded(Class<T> type, T target, java.util.function.BooleanSupplier cut) {
        return type.cast(java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (p, m, a) -> {
                    if (m.getDeclaringClass() != Object.class && cut.getAsBoolean()) {
                        throw new ClusterUnavailableException("cut", null);
                    }
                    try {
                        return m.invoke(target, a);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                }));
    }

    private static <T> T failing(Class<T> type) {
        return type.cast(java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (p, m, a) -> {
                    if (m.getDeclaringClass() == Object.class) {
                        return switch (m.getName()) {
                            case "hashCode" -> System.identityHashCode(p);
                            case "equals" -> p == a[0];
                            default -> "down " + type.getSimpleName();
                        };
                    }
                    throw new ClusterUnavailableException("down", null);
                }));
    }
}
