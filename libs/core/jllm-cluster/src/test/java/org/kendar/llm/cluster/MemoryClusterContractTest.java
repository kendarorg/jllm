package org.kendar.llm.cluster;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** The contract on the in-memory backend, on a clock the test moves; plus its bounds. */
class MemoryClusterContractTest extends ClusterContractTest {

    /** A clock moved by the test. */
    static final class MovableClock extends Clock {
        private volatile Instant now = Instant.parse("2026-01-01T00:00:00Z");

        void advance(Duration d) {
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

    private MovableClock clock;
    private MemoryExpiringStore expiring;
    private MemorySharedCounters counters;
    private MemoryLeaseLock locks;
    private MemoryClusterEvents events;
    private final Map<String, Cluster> nodes = new HashMap<>();

    @BeforeEach
    void backend() {
        clock = new MovableClock();
        expiring = new MemoryExpiringStore(clock);
        counters = new MemorySharedCounters(clock);
        locks = new MemoryLeaseLock(clock);
        events = new MemoryClusterEvents(clock);
        nodes.clear();
    }

    @Override
    protected Cluster cluster(String nodeId) {
        return nodes.computeIfAbsent(nodeId, id -> new Cluster(id, Cluster.MEMORY, expiring, counters, locks, events,
                new MemoryClusterSignals(id), null, null, null));
    }

    @Override
    protected void advance(Duration d) {
        clock.advance(d);
    }

    @Test
    void memoryClusterIsNotShared() {
        Cluster c = Cluster.memory();
        assertFalse(c.shared());
        assertEquals(Cluster.MEMORY, c.backend());
        c.ping();
        c.close();
    }

    @Test
    void expiringStoreIsBounded() {
        MemoryExpiringStore s = new MemoryExpiringStore(clock, 3);
        s.put("a", "1", Duration.ofMinutes(1));
        s.put("b", "1", Duration.ofMinutes(3));
        s.put("c", "1", Duration.ofMinutes(2));
        s.put("d", "1", Duration.ofMinutes(4));
        assertEquals(3, s.size());
        assertTrue(s.get("a").isEmpty(), "the soonest to expire went");
        assertTrue(s.get("d").isPresent());
    }

    @Test
    void countersAreBoundedAndForgetFullBucketsFirst() {
        MemorySharedCounters c = new MemorySharedCounters(clock, 2);
        c.bucket("full", SharedCounters.BucketOp.PEEK, 5, Duration.ofMinutes(1), 1);
        c.bucket("used", SharedCounters.BucketOp.TAKE, 5, Duration.ofMinutes(1), 5);
        c.add("n", 1, Duration.ofMinutes(1));
        assertEquals(2, c.size());
        assertFalse(c.bucket("used", SharedCounters.BucketOp.PEEK, 5, Duration.ofMinutes(1), 1).allowed(),
                "the used bucket was kept");
    }

    @Test
    void leaderSkipsWhenTheBackendIsDown() {
        LeaseLock down = new LeaseLock() {
            @Override
            public boolean acquire(String name, String owner, Duration ttl) {
                throw new ClusterUnavailableException("down", null);
            }

            @Override
            public boolean renew(String name, String owner, Duration ttl) {
                throw new ClusterUnavailableException("down", null);
            }

            @Override
            public boolean release(String name, String owner) {
                throw new ClusterUnavailableException("down", null);
            }

            @Override
            public java.util.Optional<String> owner(String name) {
                throw new ClusterUnavailableException("down", null);
            }
        };
        Cluster c = new Cluster("n", "test", expiring, counters, down, events, new MemoryClusterSignals("n"), null, null, null);
        assertFalse(c.runAsLeader("job", Duration.ofMinutes(1), () -> fail("must not run")));
        c.failOpen("rate limit", new ClusterUnavailableException("down", null));
        assertEquals(1, c.failOpenCount());
        assertTrue(c.shared());
    }
}
