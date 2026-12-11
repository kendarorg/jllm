package org.kendar.llm.web.commons.auth;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

/** Sign-in locks over a shared cluster: two nodes see one lock; a backend that is down refuses every attempt. */
class SharedLoginThrottleTest {

    private final org.kendar.llm.cluster.SharedTestBackend shared = new org.kendar.llm.cluster.SharedTestBackend();
    private final LoginThrottle a = new SharedLoginThrottle(shared.node("a"));
    private final LoginThrottle b = new SharedLoginThrottle(shared.node("b"));

    @Test
    void failuresOnTwoNodesLockTheLoginOnBoth() {
        String key = LoginThrottle.userKey("rita", "10.0.0.1");
        assertEquals(0, a.begin(key));
        a.failure(key);
        assertEquals(0, b.begin(key));
        b.failure(key);
        assertEquals(0, a.begin(key));
        a.failure(key); // the third: locked
        long left = b.begin(key);
        assertTrue(left > 29 * 60 && left <= 30 * 60, "locked on the other node too: " + left);
        assertTrue(a.lockedForUser("rita") > 0);
        shared.moving().advance(Duration.ofMinutes(31));
        assertEquals(0, b.begin(key), "free after the lock");
    }

    @Test
    void attemptsInFlightUseUpTheWindow() {
        String key = LoginThrottle.userKey("rita", "x");
        for (int i = 0; i < LoginThrottle.USER_MAX_FAILURES; i++) assertEquals(0, (i % 2 == 0 ? a : b).begin(key));
        assertEquals(1, a.begin(key), "exhausted, not locked yet: refused");
        a.success(key);
        assertEquals(0, b.begin(key), "a success starts a login again");
    }

    @Test
    void theAdministratorUnlocksEverywhere() {
        String k1 = LoginThrottle.userKey("rita", "1");
        String k2 = LoginThrottle.userKey("rita", "2");
        for (String k : new String[]{k1, k2}) {
            for (int i = 0; i < LoginThrottle.USER_MAX_FAILURES; i++) {
                a.begin(k);
                a.failure(k);
            }
        }
        assertTrue(b.lockedFor(k1) > 0 && b.lockedFor(k2) > 0);
        assertTrue(b.resetUser("rita"));
        assertEquals(0, a.lockedForUser("rita"));
        assertEquals(0, a.begin(k1));
    }

    @Test
    void anAddressIsNotRefundedBySuccess() {
        for (int i = 0; i < LoginThrottle.ADDRESS_MAX_ATTEMPTS; i++) {
            assertEquals(0, a.begin("10.0.0.9"));
            a.success("10.0.0.9");
        }
        assertTrue(b.begin("10.0.0.9") > 0);
    }

    @Test
    void failsClosedWhenTheBackendIsDown() {
        LoginThrottle down = new SharedLoginThrottle(org.kendar.llm.cluster.SharedTestBackend.down("down"));
        assertEquals(SharedLoginThrottle.UNAVAILABLE_SECONDS, down.begin("id:x"));
        assertEquals(SharedLoginThrottle.UNAVAILABLE_SECONDS, down.lockedFor("id:x"));
        assertEquals(SharedLoginThrottle.UNAVAILABLE_SECONDS, down.lockedForUser("x"));
        down.failure("id:x"); // no exception
        down.success("id:x");
    }
}
