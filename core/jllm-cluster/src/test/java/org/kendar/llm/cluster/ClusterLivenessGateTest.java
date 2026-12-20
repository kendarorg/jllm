package org.kendar.llm.cluster;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/** A shared cluster takes no leader job while its {@link NodeLiveness} does not hold the liveness lease. */
class ClusterLivenessGateTest {

    private static final Duration TTL = Duration.ofMillis(500);
    private final SharedTestBackend backend = new SharedTestBackend(Clock.systemUTC());

    private static void await(BooleanSupplier condition, String what) {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > end) fail("Not seen in 5 s: " + what);
            sleep(20);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fail("interrupted");
        }
    }

    @Test
    void aSharedClusterWithoutLivenessIsNotGated() {
        Cluster c = backend.node("a");
        assertTrue(c.live());
    }

    @Test
    void aSharedClusterIsLiveOnlyOnceItsLivenessTookTheLease() {
        AtomicBoolean cut = new AtomicBoolean(true);
        Cluster c = SharedTestBackend.cuttable(backend.node("a"), cut::get);
        NodeLiveness l = new NodeLiveness(c, TTL);
        try {
            assertFalse(c.live(), "built: not live before the start takes the lease");
            l.start(); // the backend is down: the start goes on, not live
            assertFalse(c.live());
            assertFalse(c.runAsLeader("job", TTL, () -> fail("not live: no leader job")));
            cut.set(false);
            await(c::live, "live once the lease is taken");
            assertTrue(c.runAsLeader("job", TTL, () -> { }), "live: it may lead");

            cut.set(true);
            sleep(TTL.toMillis() * 2);
            assertTrue(c.live(), "renewals that fail do not end the liveness");
            cut.set(false);
            sleep(TTL.toMillis());
            assertTrue(c.live());
            assertFalse(l.lost());
        } finally {
            l.close();
        }
        assertFalse(c.live(), "closed: not live");
    }

    @Test
    void aMemoryClusterIsNeverGated() {
        Cluster c = Cluster.memory("m", Clock.systemUTC());
        NodeLiveness l = new NodeLiveness(c, TTL);
        try {
            assertTrue(c.live());
        } finally {
            l.close();
        }
    }
}
