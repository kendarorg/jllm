package org.kendar.llm.harness.sandbox;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class InMemorySandboxLeaseStoreTest {

    /** A clock the test moves. */
    static final class MovingClock extends Clock {
        volatile long millis = 1000;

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
            return Instant.ofEpochMilli(millis);
        }
    }

    private final MovingClock clock = new MovingClock();
    private final SandboxLeaseStore s = new InMemorySandboxLeaseStore(clock);

    @Test
    void onlyOneOfTwoNodesWinsAndTheOwnerRenews() throws Exception {
        AtomicInteger wins = new AtomicInteger();
        CountDownLatch go = new CountDownLatch(1);
        Thread[] ts = new Thread[2];
        for (int i = 0; i < 2; i++) {
            String node = "n" + i;
            ts[i] = new Thread(() -> {
                try {
                    go.await();
                } catch (InterruptedException e) {
                    return;
                }
                if (s.tryAcquire("chat/1", "c", "default", node, 500)) wins.incrementAndGet();
            });
            ts[i].start();
        }
        go.countDown();
        for (Thread t : ts) t.join();
        assertEquals(1, wins.get());
        String owner = s.get("chat/1").orElseThrow().nodeId();
        String other = owner.equals("n0") ? "n1" : "n0";
        clock.millis = 1200;
        assertTrue(s.renew("chat/1", owner, 500));
        assertFalse(s.renew("chat/1", other, 500));
        assertEquals(1700, s.get("chat/1").orElseThrow().leaseUntil(), "the store's clock, not the caller's");
    }

    @Test
    void takeoverAfterExpiryTouchKeepsTheMaxAndReleaseDeletes() {
        assertTrue(s.tryAcquire("k", "c", "h", "A", 100));
        clock.millis = 1100;
        assertFalse(s.tryAcquire("k", "c", "h", "B", 100), "not yet expired");
        clock.millis = 1101;
        assertTrue(s.tryAcquire("k", "c", "h", "B", 100));
        clock.millis = 5000;
        s.touch("k");
        assertEquals(5000, s.get("k").orElseThrow().lastUsed());
        assertEquals("B", s.get("k").orElseThrow().nodeId());
        assertEquals(1, s.all().size());
        s.release("k");
        assertTrue(s.get("k").isEmpty());
    }

    @Test
    void aLiveLeaseIsTakenOverOnlyFromTheNodeNamedDead() {
        assertTrue(s.tryAcquire("k", "c", "h", "A", 60_000));
        assertFalse(s.takeOver("k", "X", "B", 60_000), "A is not the node named dead");
        assertTrue(s.takeOver("k", "A", "B", 60_000));
        assertEquals("B", s.get("k").orElseThrow().nodeId());
        assertFalse(s.takeOver("missing", "A", "B", 60_000));
    }
}
