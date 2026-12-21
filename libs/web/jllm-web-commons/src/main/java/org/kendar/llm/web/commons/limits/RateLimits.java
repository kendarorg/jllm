package org.kendar.llm.web.commons.limits;

import org.kendar.llm.harness.hooks.HookContext;
import org.kendar.llm.harness.hooks.HookResult;
import org.kendar.llm.web.commons.admin.AdminAudit;

import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.ToIntFunction;

/**
 * The rate limits of the users, from the {@code limits} setting of their role ({@link RoleLimits}), with counters per
 * user ({@link RateLimiter}). The role is read at every call, so a change of the role or of its limits applies at the
 * next request. Each refusal is a {@link Refusal}; the first of a user, key and window is also raised as the
 * {@code limit.hit} audit event.
 */
public final class RateLimits {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(RateLimits.class);

    /** Tools whose wall time counts as sandbox time. */
    public static final Set<String> SANDBOX_TOOLS = Set.of("bash");

    public static final String ANONYMOUS = "anonymousPerMinute";

    private static final Duration MINUTE = Duration.ofMinutes(1);
    private static final Duration HOUR = Duration.ofHours(1);
    private static final Duration DAY = Duration.ofDays(1);

    /** Nothing is ever limited. */
    public static final RateLimits NONE = new RateLimits(id -> RoleLimits.NONE, id -> 0, id -> 0, null,
            new InMemoryRateLimiter(Clock.systemUTC()), new LocalUsageLedger(Clock.systemUTC()), 0);

    /**
     * @param limit      the key of the limit hit
     * @param retryAfter seconds to wait; 0 when waiting does not help (a count to bring down)
     * @param message    what the user is told
     */
    public record Refusal(String limit, long retryAfter, String message) {
        public RateLimitedException toException() {
            return new RateLimitedException(this);
        }
    }

    private final Function<String, RoleLimits> limitsOf;
    private final ToIntFunction<String> runningOf;
    private final ToIntFunction<String> chatsOf;
    private final Function<HookContext, HookResult> hooks;
    private final int anonymousPerMinute;
    private final RateLimiter limiter;
    private final UsageLedger ledger;

    /**
     * What the user did, whatever their limits: {@code {requests, runs, toolCalls, sandboxMillis, uploadBytes}}, counted
     * when the action was let through. {@link LocalUsageLedger}: per node since the start; {@link SharedUsageLedger}:
     * over the cluster.
     */
    public Map<String, Long> usedOf(String userId) {
        return ledger.usedOf(userId);
    }

    /**
     * @param limitsOf           the limits of a user id (their role's); {@link RoleLimits#NONE} when unknown
     * @param runningOf          runs in flight of a user id
     * @param chatsOf            chats owned by a user id
     * @param hooks              where {@code limit.hit} is raised; null = logged only
     * @param limiter            the counters: {@link InMemoryRateLimiter} per node, {@link SharedRateLimiter} over the cluster
     * @param ledger             the usage and hit tallies of the admin views: {@link LocalUsageLedger} or {@link SharedUsageLedger}
     * @param anonymousPerMinute per address, for the sign-in endpoints; 0 = none
     */
    public RateLimits(Function<String, RoleLimits> limitsOf, ToIntFunction<String> runningOf,
                      ToIntFunction<String> chatsOf, Function<HookContext, HookResult> hooks, RateLimiter limiter,
                      UsageLedger ledger, int anonymousPerMinute) {
        this.limitsOf = limitsOf;
        this.runningOf = runningOf;
        this.chatsOf = chatsOf;
        this.hooks = hooks;
        this.anonymousPerMinute = Math.max(0, anonymousPerMinute);
        this.limiter = limiter;
        this.ledger = ledger;
    }

    private RoleLimits limits(String userId) {
        if (userId == null) return RoleLimits.NONE;
        try {
            RoleLimits l = limitsOf.apply(userId);
            return l == null ? RoleLimits.NONE : l;
        } catch (RuntimeException e) { // boundary: a bad stored entry must not lock everybody out
            log.warn("The limits of user {} cannot be read, none apply: {}", userId, e.toString());
            return RoleLimits.NONE;
        }
    }

    /** Drops the counters of a deleted user, and what was audited for them. Idempotent. */
    public void forgetUser(String userId) {
        if (userId == null) return;
        limiter.forgetOwner(userId);
        ledger.forget(userId);
    }

    /**
     * How often the user was refused by a limit: {@code {total, last, byKey}} ({@code last} an ISO instant, null when
     * never). Every refusal, not once per window like the audit event.
     */
    public Map<String, Object> hitsOf(String userId) {
        return ledger.hitsOf(userId);
    }

    /** Runs in flight of the user now. */
    public int running(String userId) {
        return userId == null ? 0 : runningOf.applyAsInt(userId);
    }

    /** The users with limit hits, with their total. */
    public Map<String, Long> hitTotals() {
        return ledger.hitTotals();
    }

    // ---- checks

    /** One authenticated API request. */
    public Refusal request(String userId) {
        long n = limits(userId).requestsPerMinute();
        var r = limiter.tryAcquire(userId, "requestsPerMinute", n, MINUTE, 1);
        if (r.allowed()) {
            ledger.count(userId, "requests", 1);
            return null;
        }
        return refuse(userId, "requestsPerMinute", n, MINUTE, r.retryAfter(),
                "Too many requests: the limit is " + n + " per minute");
    }

    /** Whether a run may start, counting nothing: the check of the request that starts a chat turn. */
    public Refusal peekRun(String userId) {
        RoleLimits l = limits(userId);
        var c = concurrency(userId, l, 0);
        if (c != null) return c;
        var r = limiter.peek(userId, "runsPerHour", l.runsPerHour(), HOUR, 1);
        return r.allowed() ? null : refuse(userId, "runsPerHour", l.runsPerHour(), HOUR, r.retryAfter(),
                "Too many runs: the limit is " + l.runsPerHour() + " per hour");
    }

    /**
     * A run starts (the run is already counted as running): takes one of the runs of the hour and checks how many are
     * in flight.
     */
    public Refusal beginRun(String userId) {
        RoleLimits l = limits(userId);
        var c = concurrency(userId, l, 1);
        if (c != null) return c;
        var r = limiter.tryAcquire(userId, "runsPerHour", l.runsPerHour(), HOUR, 1);
        if (r.allowed()) {
            ledger.count(userId, "runs", 1);
            return null;
        }
        return refuse(userId, "runsPerHour", l.runsPerHour(), HOUR, r.retryAfter(),
                "Too many runs: the limit is " + l.runsPerHour() + " per hour");
    }

    private Refusal concurrency(String userId, RoleLimits l, int own) {
        long n = l.concurrentRuns();
        if (n <= 0 || userId == null) return null;
        // 'own' is the run that is being checked and is already in the count
        if (runningOf.applyAsInt(userId) - own < n) return null;
        return refuse(userId, "concurrentRuns", n, HOUR, 1,
                "Too many runs at the same time: the limit is " + n + "; wait for one to finish");
    }

    /** A tool call: one of the calls of the day; a sandbox tool also needs sandbox time left. */
    public Refusal toolCall(String userId, String tool) {
        RoleLimits l = limits(userId);
        var r = limiter.tryAcquire(userId, "toolCallsPerDay", l.toolCallsPerDay(), DAY, 1);
        if (r.allowed()) ledger.count(userId, "toolCalls", 1);
        if (!r.allowed()) {
            return refuse(userId, "toolCallsPerDay", l.toolCallsPerDay(), DAY, r.retryAfter(),
                    "Tool call limit reached: " + l.toolCallsPerDay() + " per day");
        }
        if (tool != null && SANDBOX_TOOLS.contains(tool) && l.sandboxMinutesPerDay() > 0) {
            var s = limiter.peek(userId, "sandboxMinutesPerDay", ms(l.sandboxMinutesPerDay()), DAY, 1);
            if (!s.allowed()) {
                return refuse(userId, "sandboxMinutesPerDay", l.sandboxMinutesPerDay(), DAY, s.retryAfter(),
                        "Sandbox time limit reached: " + l.sandboxMinutesPerDay() + " minutes per day");
            }
        }
        return null;
    }

    /** A sandbox command ran for {@code millis}. */
    public void sandboxTime(String userId, long millis) {
        long minutes = limits(userId).sandboxMinutesPerDay();
        ledger.count(userId, "sandboxMillis", millis);
        limiter.charge(userId, "sandboxMinutesPerDay", ms(minutes), DAY, millis);
    }

    private static long ms(long minutes) {
        return minutes * 60_000L;
    }

    /** An upload of {@code bytes}. */
    public Refusal upload(String userId, long bytes) {
        long n = limits(userId).uploadBytesPerDay();
        var r = limiter.tryAcquire(userId, "uploadBytesPerDay", n, DAY, Math.max(1, bytes));
        if (r.allowed()) {
            ledger.count(userId, "uploadBytes", bytes);
            return null;
        }
        return refuse(userId, "uploadBytesPerDay", n, DAY, r.retryAfter(),
                "Upload limit reached: " + n + " bytes per day");
    }

    /** A new chat, when the user owns {@code owned} already. */
    public Refusal chats(String userId, java.util.function.IntSupplier owned) {
        long n = limits(userId).chats();
        if (n <= 0 || owned.getAsInt() < n) return null;
        return refuse(userId, "chats", n, DAY, 0, "Chat limit reached: " + n + " chats; delete one first");
    }

    /** A call to a sign-in endpoint from {@code address}. */
    public Refusal anonymous(String address) {
        if (anonymousPerMinute <= 0) return null;
        String who = address == null ? "unknown" : address;
        var r = limiter.tryAcquire(who, ANONYMOUS, anonymousPerMinute, MINUTE, 1);
        return r.allowed() ? null : refuse(who, ANONYMOUS, anonymousPerMinute, MINUTE, r.retryAfter(),
                "Too many sign-in attempts from this address: the limit is " + anonymousPerMinute + " per minute");
    }

    private Refusal refuse(String owner, String key, long limit, Duration window, long retryAfter, String message) {
        if (!ANONYMOUS.equals(key)) ledger.hit(owner, key);
        if (ledger.firstInWindow(owner, key, window)) {
            AdminAudit.raise(hooks, ANONYMOUS.equals(key) ? "anonymous" : owner, "limit.hit", owner,
                    key + " (limit " + limit + ")");
        }
        return new Refusal(key, retryAfter, message + (retryAfter > 0 ? ". Try again in " + retryAfter + " seconds." : "."));
    }

    // ---- what the user sees

    /** The limits of the user and what is used of them now, for {@code GET /api/me/limits}. */
    public Map<String, Object> view(String userId) {
        RoleLimits l = limits(userId);
        Map<String, Object> limits = new LinkedHashMap<>();
        Map<String, Object> usage = new LinkedHashMap<>();
        for (String k : RoleLimits.KEYS) limits.put(k, l.get(k));
        usage.put("requestsPerMinute", bucket(userId, "requestsPerMinute", l.requestsPerMinute(), MINUTE, 1));
        usage.put("runsPerHour", bucket(userId, "runsPerHour", l.runsPerHour(), HOUR, 1));
        usage.put("concurrentRuns", Map.of("used", runningOf.applyAsInt(userId)));
        usage.put("toolCallsPerDay", bucket(userId, "toolCallsPerDay", l.toolCallsPerDay(), DAY, 1));
        // the bucket of the sandbox time counts milliseconds: shown in minutes
        Map<String, Object> sandbox = bucket(userId, "sandboxMinutesPerDay", ms(l.sandboxMinutesPerDay()), DAY, 60_000d);
        usage.put("sandboxMinutesPerDay", sandbox);
        usage.put("uploadBytesPerDay", bucket(userId, "uploadBytesPerDay", l.uploadBytesPerDay(), DAY, 1));
        usage.put("chats", Map.of("used", chatsOf.applyAsInt(userId)));
        return Map.of("limits", limits, "usage", usage);
    }

    private Map<String, Object> bucket(String userId, String key, long limit, Duration window, double unit) {
        double[] u = limiter.used(userId, key, limit, window);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("used", (long) Math.ceil(u[0] / unit));
        m.put("resetsInSeconds", (long) u[1]);
        return m;
    }
}
