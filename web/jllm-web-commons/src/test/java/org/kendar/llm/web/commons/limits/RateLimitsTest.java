package org.kendar.llm.web.commons.limits;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.hooks.HookContext;
import org.kendar.llm.harness.hooks.HookEvent;
import org.kendar.llm.harness.hooks.HookResult;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;

/** The per user limits: each key at 0 (never) and at N (N+1 refused), isolation, role change, audit once, anonymous. */
class RateLimitsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final class TestClock extends Clock {
        volatile Instant now = Instant.parse("2030-01-01T12:00:00Z");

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

        void advance(long seconds) {
            now = now.plusSeconds(seconds);
        }
    }

    private final TestClock clock = new TestClock();
    /** The limits per user id: tests change them to change the "role". */
    private final Map<String, RoleLimits> limitsOf = new ConcurrentHashMap<>();
    private final Map<String, Integer> running = new ConcurrentHashMap<>();
    private final Map<String, Integer> chats = new ConcurrentHashMap<>();
    private final List<String> audit = new ArrayList<>();

    private RateLimits limits(int anonymous) {
        return new RateLimits(id -> limitsOf.getOrDefault(id, RoleLimits.NONE), id -> running.getOrDefault(id, 0),
                id -> chats.getOrDefault(id, 0),
                ctx -> {
                    audit.add(ctx.input().path("action").asText() + " " + ctx.input().path("target").asText()
                            + " " + ctx.input().path("detail").asText());
                    return HookResult.allow();
                }, new InMemoryRateLimiter(clock), new LocalUsageLedger(clock), anonymous);
    }

    private static RoleLimits only(String key, long n) {
        var o = MAPPER.createObjectNode();
        o.put(key, n);
        return RoleLimits.parse(o);
    }

    @Test
    void everyKeyAtZeroNeverLimits() {
        RateLimits l = limits(0);
        for (int i = 0; i < 500; i++) {
            assertNull(l.request("u"));
            assertNull(l.beginRun("u"));
            assertNull(l.peekRun("u"));
            assertNull(l.toolCall("u", "bash"));
            l.sandboxTime("u", 3_600_000);
            assertNull(l.upload("u", 1_000_000_000L));
            assertNull(l.chats("u", () -> 100_000));
            assertNull(l.anonymous("10.0.0.1"));
        }
        assertTrue(audit.isEmpty());
        assertTrue(RoleLimits.NONE.none());
    }

    @Test
    void atNTheNextOneIsRefused() {
        RateLimits l = limits(0);
        limitsOf.put("u", only("requestsPerMinute", 3));
        for (int i = 0; i < 3; i++) assertNull(l.request("u"));
        var r = l.request("u");
        assertNotNull(r);
        assertEquals("requestsPerMinute", r.limit());
        assertTrue(r.retryAfter() >= 1 && r.retryAfter() <= 60);

        limitsOf.put("u", only("runsPerHour", 2));
        assertNull(l.beginRun("u"));
        assertNull(l.beginRun("u"));
        assertEquals("runsPerHour", l.beginRun("u").limit());
        assertEquals("runsPerHour", l.peekRun("u").limit());

        limitsOf.put("u", only("toolCallsPerDay", 2));
        assertNull(l.toolCall("u", "read_file"));
        assertNull(l.toolCall("u", "read_file"));
        assertEquals("toolCallsPerDay", l.toolCall("u", "read_file").limit());

        limitsOf.put("u", only("uploadBytesPerDay", 100));
        assertNull(l.upload("u", 60));
        assertNull(l.upload("u", 40));
        assertEquals("uploadBytesPerDay", l.upload("u", 1).limit());
        assertEquals("uploadBytesPerDay", l.upload("u", 1_000).limit(), "more than the whole limit never fits");

        limitsOf.put("u", only("chats", 2));
        assertNull(l.chats("u", () -> 1));
        var c = l.chats("u", () -> 2);
        assertEquals("chats", c.limit());
        assertEquals(0, c.retryAfter(), "waiting does not help a count");
    }

    @Test
    void concurrentRunsCountsTheRunsInFlight() {
        RateLimits l = limits(0);
        limitsOf.put("u", only("concurrentRuns", 2));
        running.put("u", 1);
        assertNull(l.peekRun("u"));
        running.put("u", 2);
        assertEquals("concurrentRuns", l.peekRun("u").limit());
        assertNull(l.beginRun("u"), "this run is one of the two");
        running.put("u", 3);
        assertEquals("concurrentRuns", l.beginRun("u").limit());
    }

    @Test
    void sandboxTimeIsChargedAfterTheCommandAndChecksBeforeTheNext() {
        RateLimits l = limits(0);
        limitsOf.put("u", only("sandboxMinutesPerDay", 2));
        assertNull(l.toolCall("u", "bash"));
        l.sandboxTime("u", 90_000);
        assertNull(l.toolCall("u", "bash"), "30 s left");
        l.sandboxTime("u", 40_000);
        var r = l.toolCall("u", "bash");
        assertEquals("sandboxMinutesPerDay", r.limit());
        assertNull(l.toolCall("u", "read_file"), "only sandbox tools need sandbox time");
        clock.advance(4 * 3600);
        assertNull(l.toolCall("u", "bash"), "the time comes back");
    }

    @Test
    void theBucketRefillsOverTheWindow() {
        RateLimits l = limits(0);
        limitsOf.put("u", only("requestsPerMinute", 60));
        for (int i = 0; i < 60; i++) assertNull(l.request("u"));
        assertNotNull(l.request("u"));
        clock.advance(2);
        assertNull(l.request("u"));
        assertNull(l.request("u"));
        assertNotNull(l.request("u"));
    }

    @Test
    void usersOfOneRoleCountSeparately() {
        RateLimits l = limits(0);
        var role = only("requestsPerMinute", 2);
        limitsOf.put("alice", role);
        limitsOf.put("bob", role);
        assertNull(l.request("alice"));
        assertNull(l.request("alice"));
        assertNotNull(l.request("alice"));
        assertNull(l.request("bob"), "bob has his own allowance");
        assertNull(l.request("bob"));
        assertNotNull(l.request("bob"));
        assertNull(l.request("carol"), "a user of a role without limits");
    }

    @Test
    void aChangeOfTheRoleAppliesAtTheNextCall() {
        RateLimits l = limits(0);
        limitsOf.put("u", only("requestsPerMinute", 1));
        assertNull(l.request("u"));
        assertNotNull(l.request("u"));
        limitsOf.put("u", only("requestsPerMinute", 5)); // raised: room at once
        assertNull(l.request("u"));
        limitsOf.put("u", RoleLimits.NONE); // lifted
        for (int i = 0; i < 50; i++) assertNull(l.request("u"));
        limitsOf.put("u", only("requestsPerMinute", 2)); // set again: clamped, not a fresh 2 after 50 free calls
        assertNull(l.request("u"));
        assertNull(l.request("u"));
        assertNotNull(l.request("u"));
    }

    @Test
    void theAuditEventIsRaisedOncePerUserKeyAndWindow() {
        RateLimits l = limits(0);
        limitsOf.put("u", only("requestsPerMinute", 1));
        limitsOf.put("v", only("requestsPerMinute", 1));
        l.request("u");
        for (int i = 0; i < 10; i++) assertNotNull(l.request("u"));
        assertEquals(List.of("limit.hit u requestsPerMinute (limit 1)"), audit);
        l.request("v");
        l.request("v");
        assertEquals(2, audit.size(), "another user has an event of their own");
        clock.advance(120); // the next window
        l.request("u");
        l.request("u");
        assertEquals(3, audit.size());
    }

    @Test
    void everyRefusalIsCountedPerUserAndKeyUntilTheUserIsForgotten() {
        RateLimits l = limits(0);
        limitsOf.put("u", only("requestsPerMinute", 1));
        assertEquals(0L, l.hitsOf("u").get("total"));
        assertNull(l.hitsOf("u").get("last"));
        l.request("u");
        for (int i = 0; i < 4; i++) assertNotNull(l.request("u")); // the audit event is once, the count is every refusal
        var h = l.hitsOf("u");
        assertEquals(4L, h.get("total"));
        assertEquals(java.util.Map.of("requestsPerMinute", 4L), h.get("byKey"));
        assertNotNull(h.get("last"));
        assertEquals(java.util.Map.of("u", 4L), l.hitTotals());
        running.put("u", 2);
        assertEquals(2, l.running("u"));
        l.forgetUser("u");
        assertEquals(0L, l.hitsOf("u").get("total"));
        assertEquals(0, l.hitTotals().size());
    }

    @Test
    void anonymousIsPerAddress() {
        RateLimits l = limits(2);
        assertNull(l.anonymous("1.1.1.1"));
        assertNull(l.anonymous("1.1.1.1"));
        var r = l.anonymous("1.1.1.1");
        assertEquals("anonymousPerMinute", r.limit());
        assertNull(l.anonymous("2.2.2.2"));
        assertTrue(audit.get(0).startsWith("limit.hit 1.1.1.1 anonymousPerMinute"));
    }

    @Test
    void aBrokenStoredEntryLimitsNobody() {
        RateLimits l = new RateLimits(id -> {
            throw new IllegalArgumentException("bad");
        }, id -> 0, id -> 0, null, new InMemoryRateLimiter(clock), new LocalUsageLedger(clock), 0);
        assertNull(l.request("u"));
    }

    @Test
    void theViewShowsLimitsAndUsage() {
        RateLimits l = limits(0);
        limitsOf.put("u", RoleLimits.parse(json("{\"requestsPerMinute\":10,\"chats\":5,\"uploadBytesPerDay\":1000}")));
        l.request("u");
        l.upload("u", 400);
        running.put("u", 1);
        chats.put("u", 2);
        @SuppressWarnings("unchecked")
        Map<String, Object> limits = (Map<String, Object>) l.view("u").get("limits");
        @SuppressWarnings("unchecked")
        Map<String, Map<String, Object>> usage = (Map<String, Map<String, Object>>) l.view("u").get("usage");
        assertEquals(10L, limits.get("requestsPerMinute"));
        assertEquals(0L, limits.get("runsPerHour"));
        assertEquals(1L, usage.get("requestsPerMinute").get("used"));
        assertEquals(400L, usage.get("uploadBytesPerDay").get("used"));
        assertEquals(2, usage.get("chats").get("used"));
        assertEquals(1, usage.get("concurrentRuns").get("used"));
    }

    private static JsonNode json(String s) {
        try {
            return MAPPER.readTree(s);
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        }
    }

    // ---- the setting

    @Test
    void theSettingIsStrict() {
        assertEquals(RoleLimits.NONE, RoleLimits.parse(json("{}")));
        assertEquals(5, RoleLimits.parse(json("{\"chats\":5}")).chats());
        assertEquals("{\"chats\":5}", RoleLimits.parse(json("{\"chats\":5,\"runsPerHour\":0}")).toJson().toString());
        for (String bad : new String[]{"[]", "5", "{\"chats\":-1}", "{\"chats\":1.5}", "{\"chats\":\"5\"}",
                "{\"bogus\":1}", "{\"chats\":1e30}", "{\"requestsPerMinute\":9999999999999999}"}) {
            assertThrows(IllegalArgumentException.class, () -> RoleLimits.parse(json(bad)), bad);
        }
    }

    // ---- the hooks

    @Test
    void theHooksDenyWithAMessage() throws Exception {
        RateLimits l = limits(0);
        var hooks = new LimitHooks(l, chat -> "orphan".equals(chat) ? null : "u");
        limitsOf.put("u", RoleLimits.parse(json("{\"runsPerHour\":1,\"toolCallsPerDay\":1,\"sandboxMinutesPerDay\":1}")));

        var run = HookContext.before(HookEvent.PRE_AGENT, "c1", HookContext.MAIN, "hi");
        assertFalse(hooks.preAgent().run(run).denied());
        var second = hooks.preAgent().run(run);
        assertTrue(second.denied());
        assertTrue(second.denyReason().contains("per hour"), second.denyReason());
        assertFalse(hooks.preAgent().run(HookContext.before(HookEvent.PRE_AGENT, "c1", "explore", "x")).denied(),
                "a sub-agent is not a run");

        assertFalse(hooks.preTool().run(HookContext.preTool("c1", "bash", null)).denied());
        var denied = hooks.preTool().run(HookContext.preTool("c1", "bash", null));
        assertTrue(denied.denied());
        assertTrue(denied.denyReason().contains("Tool call limit"), denied.denyReason());

        limitsOf.put("u", only("sandboxMinutesPerDay", 1));
        hooks.postTool().run(HookContext.postTool("c1", "bash", null, "", false, 70_000));
        var sandbox = hooks.preTool().run(HookContext.preTool("c1", "bash", null));
        assertTrue(sandbox.denied());
        assertTrue(sandbox.denyReason().contains("Sandbox time"), sandbox.denyReason());
        assertFalse(hooks.preTool().run(HookContext.preTool("orphan", "bash", null)).denied(), "no owner: no limit");
    }

    @Test
    void forgettingAUserDropsTheirCountersAndOnlyTheirs() {
        var l = limits(0);
        limitsOf.put("u", only("requestsPerMinute", 1));
        limitsOf.put("v", only("requestsPerMinute", 1));
        assertNull(l.request("u"));
        assertNotNull(l.request("u"), "the bucket is empty");
        assertNull(l.request("v"));
        l.forgetUser("u");
        assertNull(l.request("u"), "a fresh bucket");
        assertNotNull(l.request("v"), "another user's counter stays");
        l.forgetUser("u"); // idempotent
        l.forgetUser(null);
    }
}
