package org.kendar.llm.web.commons.limits;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

class InMemoryRateLimiterTest {

    @Test
    void isARateLimiterThatRefusesOverTheLimitAndForgetsAnOwner() {
        RateLimiter l = new InMemoryRateLimiter(Clock.systemUTC());
        assertTrue(l.tryAcquire("u", "k", 1, Duration.ofHours(1), 1).allowed());
        var refused = l.tryAcquire("u", "k", 1, Duration.ofHours(1), 1);
        assertFalse(refused.allowed());
        assertTrue(refused.retryAfter() > 0);
        l.forgetOwner("u");
        assertTrue(l.tryAcquire("u", "k", 1, Duration.ofHours(1), 1).allowed());
    }
}
