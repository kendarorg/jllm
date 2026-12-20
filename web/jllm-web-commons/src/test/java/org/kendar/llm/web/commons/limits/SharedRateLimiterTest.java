package org.kendar.llm.web.commons.limits;

import org.junit.jupiter.api.Test;
import org.kendar.llm.cluster.Cluster;

import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Rate limits and usage tallies over a shared cluster: one limit for every node; open when the backend is down. */
class SharedRateLimiterTest {

    private final org.kendar.llm.cluster.SharedTestBackend shared = new org.kendar.llm.cluster.SharedTestBackend();

    private RateLimits limits(Cluster c) {
        return new RateLimits(id -> new RoleLimits(3, 0, 0, 0, 0, 0, 0), id -> 0, id -> 0, null,
                new SharedRateLimiter(c), new SharedUsageLedger(c), 0);
    }

    @Test
    void theLimitIsOnceOverEveryNode() {
        RateLimits a = limits(shared.node("a"));
        RateLimits b = limits(shared.node("b"));
        assertNull(a.request("u"));
        assertNull(b.request("u"));
        assertNull(a.request("u"));
        RateLimits.Refusal r = b.request("u");
        assertNotNull(r, "the fourth request of the minute, on whichever node");
        assertEquals("requestsPerMinute", r.limit());
        assertEquals(3L, b.usedOf("u").get("requests"), "usage counted over the nodes");
        assertEquals(1L, a.hitsOf("u").get("total"), "the hit is seen from the other node");
        assertEquals(Map.of("u", 1L), a.hitTotals());
        shared.moving().advance(Duration.ofMinutes(1));
        assertNull(a.request("u"), "refilled");
    }

    @Test
    void forgettingAUserClearsEveryNode() {
        RateLimits a = limits(shared.node("a"));
        RateLimits b = limits(shared.node("b"));
        for (int i = 0; i < 4; i++) a.request("u");
        b.forgetUser("u");
        assertEquals(0L, a.usedOf("u").get("requests"));
        assertEquals(0L, a.hitsOf("u").get("total"));
        assertNull(a.request("u"));
    }

    @Test
    void failsOpenWhenTheBackendIsDown() {
        Cluster down = org.kendar.llm.cluster.SharedTestBackend.down("down");
        RateLimits l = limits(down);
        for (int i = 0; i < 10; i++) assertNull(l.request("u"), "let through");
        assertTrue(down.failOpenCount() >= 10, "counted: " + down.failOpenCount());
        assertEquals(0L, l.usedOf("u").get("requests"));
        assertEquals(0, new SharedRateLimiter(down).used("u", "k", 5, Duration.ofMinutes(1))[0]);
    }
}
