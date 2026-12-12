package org.kendar.llm.web.commons;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;

/**
 * Liveness and readiness. {@link #live()} says the process answers. {@link #ready()} runs the {@link Check}s (in
 * parallel, each with its own timeout) and answers 200 {@code ready} or 503 {@code not-ready}, with no detail: the
 * public probes must not leak versions, hosts or error text. {@link #detail()} (administrators only) has the status,
 * duration and error of every check. Results are kept for a few seconds, so probes cannot load the store or the
 * Docker host.
 */
public final class HealthApi {

    /** One thing that must work for the server to take traffic. */
    @FunctionalInterface
    public interface Probe {
        /** Throws when the thing is down. @return a short note for the administrator (may be null) */
        String run() throws Exception;
    }

    /** A check found its thing down: the message is for the administrator and is shown in the detail. */
    public static final class CheckFailed extends org.kendar.llm.harness.error.HarnessException {
        public CheckFailed(String message) {
            super(message);
        }
    }

    public record Check(String name, Probe probe) {
    }

    /** Outcome of one check. */
    public record Outcome(String name, boolean up, long durationMs, String error, String note) {
    }

    /** Outcomes of one round of checks. */
    public record Snapshot(boolean ready, List<Outcome> outcomes) {
    }

    /** How long a round is reused. */
    public static final Duration CACHE = Duration.ofSeconds(5);
    /** The default timeout of one check ({@code jllm.health.timeout}). */
    public static final Duration TIMEOUT = Duration.ofSeconds(2);

    private final List<Check> checks;
    private final long timeoutNanos;
    private final long cacheNanos;
    private final LongSupplier nanos;
    private final ExecutorService pool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "jllm-health");
        t.setDaemon(true);
        return t;
    });
    private Snapshot cached;
    private long cachedAt;

    public HealthApi(List<Check> checks, Duration timeout) {
        this(checks, timeout, CACHE, System::nanoTime);
    }

    HealthApi(List<Check> checks, Duration timeout, Duration cache, LongSupplier nanos) {
        this.checks = List.copyOf(checks);
        this.timeoutNanos = timeout.toNanos();
        this.cacheNanos = cache.toNanos();
        this.nanos = nanos;
    }

    /** {@code GET /api/health/live}. */
    public Map<String, Object> live() {
        return Map.of("status", "up");
    }

    /** {@code GET /api/health/ready}: 200 or 503, body {@code {"status":"ready"|"not-ready"}} and nothing else. */
    public Reply<Map<String, Object>> ready() {
        boolean ready = snapshot().ready();
        return Reply.status(ready ? 200 : 503, Map.of("status", ready ? "ready" : "not-ready"));
    }

    /** {@code GET /api/admin/health}: the status and, per check, {@code status}, {@code durationMs}, {@code error}, {@code note}. */
    public Map<String, Object> detail() {
        Snapshot s = snapshot();
        List<Map<String, Object>> list = new ArrayList<>();
        for (Outcome o : s.outcomes()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", o.name());
            m.put("status", o.up() ? "up" : "down");
            m.put("durationMs", o.durationMs());
            if (o.error() != null) m.put("error", o.error());
            if (o.note() != null) m.put("note", o.note());
            list.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", s.ready() ? "ready" : "not-ready");
        out.put("checks", list);
        return out;
    }

    private synchronized Snapshot snapshot() {
        long now = nanos.getAsLong();
        if (cached != null && now - cachedAt < cacheNanos) return cached;
        List<Future<Outcome>> running = new ArrayList<>();
        for (Check c : checks) running.add(pool.submit(() -> run(c)));
        List<Outcome> outcomes = new ArrayList<>();
        boolean ready = true;
        for (int i = 0; i < checks.size(); i++) {
            Outcome o;
            try {
                o = running.get(i).get(); // run() bounds itself by the timeout
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                o = new Outcome(checks.get(i).name(), false, 0, "interrupted", null);
            } catch (ExecutionException e) {
                o = new Outcome(checks.get(i).name(), false, 0, describe(e.getCause()), null);
            }
            ready &= o.up();
            outcomes.add(o);
        }
        cached = new Snapshot(ready, List.copyOf(outcomes));
        cachedAt = nanos.getAsLong();
        return cached;
    }

    private Outcome run(Check c) {
        long start = System.nanoTime();
        Future<String> f = pool.submit(() -> c.probe().run());
        try {
            String note = f.get(timeoutNanos, TimeUnit.NANOSECONDS);
            return new Outcome(c.name(), true, ms(start), null, note);
        } catch (TimeoutException e) {
            f.cancel(true);
            return new Outcome(c.name(), false, ms(start), "timed out after " + timeoutNanos / 1_000_000 + " ms", null);
        } catch (InterruptedException e) {
            f.cancel(true);
            Thread.currentThread().interrupt();
            return new Outcome(c.name(), false, ms(start), "interrupted", null);
        } catch (ExecutionException e) {
            return new Outcome(c.name(), false, ms(start), describe(e.getCause()), null);
        }
    }

    private static long ms(long start) {
        return (System.nanoTime() - start) / 1_000_000;
    }

    private static String describe(Throwable t) {
        if (t == null) return "failed";
        if (!(t instanceof org.kendar.llm.harness.error.HarnessFailure)) return t.getClass().getSimpleName();
        String m = t.getMessage();
        return m == null || m.isBlank() ? t.getClass().getSimpleName() : m;
    }
}
