package org.kendar.llm.web.commons.limits;

import org.kendar.llm.harness.hooks.HookContext;
import org.kendar.llm.web.commons.admin.AdminAudit;

import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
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
            Clock.systemUTC(), new InMemoryRateLimiter(Clock.systemUTC()), 0);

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
    private final Consumer<HookContext> hooks;
    private final Clock clock;
    private final int anonymousPerMinute;
    private final RateLimiter limiter;
    private final Map<String, Long> audited = new ConcurrentHashMap<>();
    /** Every refusal by owner (not once per window like the audit event): total, last time, count by key. */
    private final Map<String, Hits> hits = new ConcurrentHashMap<>();

    /** What a user did since the process started (admin usage view): counted when the action was let through. */
    private static final class Used {
        final java.util.concurrent.atomic.AtomicLong requests = new java.util.concurrent.atomic.AtomicLong();
        final java.util.concurrent.atomic.AtomicLong runs = new java.util.concurrent.atomic.AtomicLong();
        final java.util.concurrent.atomic.AtomicLong toolCalls = new java.util.concurrent.atomic.AtomicLong();
        final java.util.concurrent.atomic.AtomicLong sandboxMillis = new java.util.concurrent.atomic.AtomicLong();
        final java.util.concurrent.atomic.AtomicLong uploadBytes = new java.util.concurrent.atomic.AtomicLong();
    }

    private final Map<String, Used> used = new ConcurrentHashMap<>();

    private Used used(String userId) {
        if (userId == null) return null;
        Used u = used.get(userId);
        if (u != null) return u;
        return used.size() < RateLimiter.MAX_BUCKETS ? used.computeIfAbsent(userId, k -> new Used()) : null;
    }

    /**
     * What the user did since this process started, whatever their limits: {@code {requests, runs, toolCalls,
     * sandboxMillis, uploadBytes}}. Per node and in memory (a restart starts again at zero).
     */
    public Map<String, Long> usedOf(String userId) {
        Used u = userId == null ? null : used.get(userId);
        Map<String, Long> m = new LinkedHashMap<>();
        m.put("requests", u == null ? 0L : u.requests.get());
        m.put("runs", u == null ? 0L : u.runs.get());
        m.put("toolCalls", u == null ? 0L : u.toolCalls.get());
        m.put("sandboxMillis", u == null ? 0L : u.sandboxMillis.get());
        m.put("uploadBytes", u == null ? 0L : u.uploadBytes.get());
        return m;
    }

    private static final class Hits {
        final java.util.concurrent.atomic.AtomicLong total = new java.util.concurrent.atomic.AtomicLong();
        volatile long last;
        final Map<String, java.util.concurrent.atomic.AtomicLong> byKey = new ConcurrentHashMap<>();
    }

    /**
     * @param limitsOf           the limits of a user id (their role's); {@link RoleLimits#NONE} when unknown
     * @param runningOf          runs in flight of a user id
     * @param chatsOf            chats owned by a user id
     * @param hooks              where {@code limit.hit} is raised; null = logged only
     * @param limiter            the counters; {@link InMemoryRateLimiter} is per node (see the TODO on a shared one)
     * @param anonymousPerMinute per address, for the sign-in endpoints; 0 = none
     */
    public RateLimits(Function<String, RoleLimits> limitsOf, ToIntFunction<String> runningOf,
                      ToIntFunction<String> chatsOf, Consumer<HookContext> hooks, Clock clock, RateLimiter limiter,
                      int anonymousPerMinute) {
        this.limitsOf = limitsOf;
        this.runningOf = runningOf;
        this.chatsOf = chatsOf;
        this.hooks = hooks;
        this.clock = clock;
        this.anonymousPerMinute = Math.max(0, anonymousPerMinute);
        this.limiter = limiter;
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
        audited.keySet().removeIf(k -> k.startsWith(userId + '\u0000'));
        hits.remove(userId);
        used.remove(userId);
    }

    /**
     * How often the user was refused by a limit since the process started: {@code {total, last, byKey}} ({@code last} an
     * ISO instant, null when never). Per node and in memory.
     */
    public Map<String, Object> hitsOf(String userId) {
        Hits h = userId == null ? null : hits.get(userId);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("total", h == null ? 0L : h.total.get());
        m.put("last", h == null ? null : java.time.Instant.ofEpochMilli(h.last).toString());
        Map<String, Long> by = new java.util.TreeMap<>();
        if (h != null) h.byKey.forEach((k, v) -> by.put(k, v.get()));
        m.put("byKey", by);
        return m;
    }

    /** Runs in flight of the user now. */
    public int running(String userId) {
        return userId == null ? 0 : runningOf.applyAsInt(userId);
    }

    /** The users with limit hits, most hits first, with their total (the admin list of active users). */
    public Map<String, Long> hitTotals() {
        Map<String, Long> m = new java.util.TreeMap<>();
        hits.forEach((k, v) -> m.put(k, v.total.get()));
        return m;
    }

    // ---- checks

    /** One authenticated API request. */
    public Refusal request(String userId) {
        long n = limits(userId).requestsPerMinute();
        var r = limiter.tryAcquire(userId, "requestsPerMinute", n, MINUTE, 1);
        if (r.allowed()) {
            Used u = used(userId);
            if (u != null) u.requests.incrementAndGet();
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
            Used u = used(userId);
            if (u != null) u.runs.incrementAndGet();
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
        if (r.allowed()) {
            Used u = used(userId);
            if (u != null) u.toolCalls.incrementAndGet();
        }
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
        Used u = used(userId);
        if (u != null && millis > 0) u.sandboxMillis.addAndGet(millis);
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
            Used u = used(userId);
            if (u != null && bytes > 0) u.uploadBytes.addAndGet(bytes);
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
        if (!ANONYMOUS.equals(key) && hits.size() < RateLimiter.MAX_BUCKETS) {
            Hits h = hits.computeIfAbsent(owner, k -> new Hits());
            h.total.incrementAndGet();
            h.last = clock.millis();
            h.byKey.computeIfAbsent(key, k -> new java.util.concurrent.atomic.AtomicLong()).incrementAndGet();
        }
        long windowId = clock.millis() / window.toMillis();
        Long previous = audited.put(owner + '\u0000' + key, windowId);
        if (audited.size() > RateLimiter.MAX_BUCKETS) audited.clear();
        if (previous == null || previous != windowId) {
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
