package org.kendar.llm.harness.sandbox;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class InMemorySandboxLeaseStoreTest {

    private final SandboxLeaseStore s = new InMemorySandboxLeaseStore();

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
                if (s.tryAcquire("chat/1", "c", "default", node, 1000, 500)) wins.incrementAndGet();
            });
            ts[i].start();
        }
        go.countDown();
        for (Thread t : ts) t.join();
        assertEquals(1, wins.get());
        String owner = s.get("chat/1").orElseThrow().nodeId();
        String other = owner.equals("n0") ? "n1" : "n0";
        assertTrue(s.renew("chat/1", owner, 1200, 500));
        assertFalse(s.renew("chat/1", other, 1200, 500));
        assertEquals(1700, s.get("chat/1").orElseThrow().leaseUntil());
    }

    @Test
    void takeoverAfterExpiryTouchKeepsTheMaxAndReleaseDeletes() {
        assertTrue(s.tryAcquire("k", "c", "h", "A", 1000, 100));
        assertFalse(s.tryAcquire("k", "c", "h", "B", 1100, 100), "not yet expired");
        assertTrue(s.tryAcquire("k", "c", "h", "B", 1101, 100));
        s.touch("k", 5000);
        s.touch("k", 3000);
        assertEquals(5000, s.get("k").orElseThrow().lastUsed());
        assertEquals("B", s.get("k").orElseThrow().nodeId());
        s.release("k");
        assertTrue(s.get("k").isEmpty());
    }
}
