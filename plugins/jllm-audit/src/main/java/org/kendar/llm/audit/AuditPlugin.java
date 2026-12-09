package org.kendar.llm.audit;

import com.fasterxml.jackson.databind.JsonNode;
import org.kendar.llm.harness.audit.AuditRecord;
import org.kendar.llm.harness.audit.AuditStore;
import org.kendar.llm.harness.hooks.HookContext;
import org.kendar.llm.harness.hooks.HookEvent;
import org.kendar.llm.harness.hooks.HookResult;
import org.kendar.llm.harness.plugin.HarnessPlugin;
import org.kendar.llm.harness.plugin.PluginRegistrar;
import org.kendar.llm.harness.util.Uuids;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/**
 * Writes the audit trail to an {@link AuditStore}. Hooks:
 * <ul>
 *   <li>{@code AUDIT}: admin changes, sandbox lifecycle, sign-in and sign-out ({@code auth.*}), approvals
 *       ({@code approval.*}); recorded as raised.</li>
 *   <li>{@code ROLE_CHANGED}: {@code role.changed}, actor {@code idp}, target the user.</li>
 *   <li>{@code POST_TOOL}: {@code tool.call}, target the tool, detail the outcome and duration. Never the output;
 *       the arguments only with {@link Options#toolArgs()}, cut to {@value #MAX_ARGS} characters.</li>
 *   <li>{@code PRE_AGENT} / {@code POST_AGENT}: {@code run.start} / {@code run.end}, target the agent. Never the
 *       prompt or the answer.</li>
 * </ul>
 * The hooks only queue the record; one writer thread appends batches to the store. A full queue blocks the caller
 * ({@link OnFull#BLOCK}, the default) or drops the record, counted in {@link #dropped()} and logged at WARN
 * ({@link OnFull#DROP}). The actor of a chat event is the chat's user, looked up by the writer. With a retention of
 * N days, records older than N days are purged once a day.
 */
public final class AuditPlugin implements HarnessPlugin, AutoCloseable {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AuditPlugin.class);

    /** Longest tool argument text kept with {@link Options#toolArgs()}. */
    public static final int MAX_ARGS = 1000;
    /** Longest actor, action, target, node or chat id kept. */
    public static final int MAX_FIELD = 255;
    /** Longest detail kept. */
    public static final int MAX_DETAIL = 2000;
    private static final int BATCH = 256;

    /** What a hook does when the queue is full. */
    public enum OnFull {
        /** Wait for room: nothing is lost, a stuck store slows the caller. */
        BLOCK,
        /** Drop the record, count it and log a warning. */
        DROP
    }

    /**
     * @param queueCapacity  records waiting for the writer, at least 1
     * @param onFull         what a full queue does
     * @param toolArgs       record the arguments of tool calls (cut to {@value #MAX_ARGS} characters)
     * @param retentionDays  days records are kept; 0 = forever
     * @param node           the name of this server, written in each record; may be null
     * @param actorOfChat    chat id to the user of the chat (null when unknown); may be null
     * @param clock          time of the records and of retention
     */
    public record Options(int queueCapacity, OnFull onFull, boolean toolArgs, int retentionDays, String node,
                          Function<String, String> actorOfChat, Clock clock) {
        public Options {
            if (queueCapacity < 1) throw new IllegalArgumentException("queueCapacity must be at least 1");
            if (retentionDays < 0) throw new IllegalArgumentException("retentionDays must be 0 or more");
            Objects.requireNonNull(onFull, "onFull");
            Objects.requireNonNull(clock, "clock");
        }

        /** 10000 records, block, no arguments, 365 days, no node, no chat users, the system clock. */
        public static Options defaults() {
            return new Options(10_000, OnFull.BLOCK, false, 365, null, null, Clock.systemUTC());
        }
    }

    private record Pending(AuditRecord record, boolean actorFromChat) {
    }

    private final AuditStore store;
    private final Options options;
    private final BlockingQueue<Pending> queue;
    private final AtomicLong dropped = new AtomicLong();
    /** Queued or being written. */
    private final AtomicLong unwritten = new AtomicLong();
    private final Thread writer;
    private final ScheduledExecutorService retention;
    private final Map<String, String> actors = new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> e) {
            return size() > 1000;
        }
    };
    private volatile boolean closed;
    private volatile long lastDropWarn;

    /** Starts the writer thread, and the daily retention sweep when records do not live forever. */
    public AuditPlugin(AuditStore store, Options options) {
        this.store = Objects.requireNonNull(store, "store");
        this.options = Objects.requireNonNull(options, "options");
        this.queue = new ArrayBlockingQueue<>(options.queueCapacity());
        this.writer = new Thread(this::writeLoop, "jllm-audit-writer");
        writer.setDaemon(true);
        writer.start();
        if (options.retentionDays() > 0) {
            retention = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "jllm-audit-retention");
                t.setDaemon(true);
                return t;
            });
            retention.scheduleWithFixedDelay(this::sweep, 1, Duration.ofDays(1).toMinutes(), TimeUnit.MINUTES);
        } else {
            retention = null;
        }
    }

    @Override
    public String id() {
        return "audit";
    }

    @Override
    public void install(PluginRegistrar r) {
        // published so a metrics plugin can count the records the store failed to write ({@link AuditStore#failures})
        if (r.services().lookup(AuditStore.class).isEmpty()) r.services().publish(AuditStore.class, store);
        r.hook(HookEvent.AUDIT, c -> {
            audit(c);
            return HookResult.allow();
        });
        r.hook(HookEvent.ROLE_CHANGED, c -> {
            roleChanged(c);
            return HookResult.allow();
        });
        r.hook(HookEvent.POST_TOOL, c -> {
            tool(c);
            return HookResult.allow();
        });
        r.hook(HookEvent.PRE_AGENT, c -> {
            run(c, "run.start", null);
            return HookResult.allow();
        });
        r.hook(HookEvent.POST_AGENT, c -> {
            run(c, "run.end", c.isError() ? "error" : "ok");
            return HookResult.allow();
        });
    }

    public AuditStore store() {
        return store;
    }

    /** Records dropped because the queue was full ({@link OnFull#DROP}). */
    public long dropped() {
        return dropped.get();
    }

    /** Records waiting for the writer. */
    public int queued() {
        return queue.size();
    }

    // ---- hooks

    private void audit(HookContext c) {
        JsonNode in = c.input();
        if (in == null) return;
        String action = text(in, "action");
        enqueue(record(text(in, "actor"), action == null ? "audit" : action, text(in, "target"),
                text(in, "detail"), text(in, "chatId") != null ? text(in, "chatId") : c.chatId()), false);
    }

    private void roleChanged(HookContext c) {
        JsonNode in = c.input();
        if (in == null) return;
        String detail = "from " + text(in, "from") + " to " + text(in, "to") + "; group " + text(in, "group")
                + "; " + text(in, "reason");
        enqueue(record("idp", "role.changed", text(in, "user"), detail, null), false);
    }

    private void tool(HookContext c) {
        StringBuilder detail = new StringBuilder(c.isError() ? "error" : "ok").append(", ").append(c.durationMs())
                .append(" ms");
        if (c.parent() != null) detail.append(", from ").append(c.parent().replaceFirst(":.*", ""));
        if (options.toolArgs() && c.input() != null) detail.append(", args: ").append(cut(c.input().toString(), MAX_ARGS));
        enqueue(record(null, "tool.call", c.tool(), detail.toString(), c.chatId()), true);
    }

    private void run(HookContext c, String action, String detail) {
        enqueue(record(null, action, c.agent() == null ? HookContext.MAIN : c.agent(), detail, c.chatId()), true);
    }

    private AuditRecord record(String actor, String action, String target, String detail, String chatId) {
        return new AuditRecord(Uuids.v7String(), Instant.now(options.clock()), cut(actor, MAX_FIELD),
                cut(action, MAX_FIELD), cut(target, MAX_FIELD), cut(detail, MAX_DETAIL), cut(options.node(), MAX_FIELD),
                cut(chatId, MAX_FIELD));
    }

    // ---- queue and writer

    private void enqueue(AuditRecord r, boolean actorFromChat) {
        Pending p = new Pending(r, actorFromChat && r.chatId() != null);
        if (closed) {
            log.warn("Audit record after close, not written: {} {}", r.action(), r.target());
            return;
        }
        if (options.onFull() == OnFull.DROP) {
            unwritten.incrementAndGet();
            if (!queue.offer(p)) {
                unwritten.decrementAndGet();
                long n = dropped.incrementAndGet();
                long now = System.currentTimeMillis();
                if (n == 1 || now - lastDropWarn > 60_000) {
                    lastDropWarn = now;
                    log.warn("Audit queue full ({} records): {} records dropped so far", options.queueCapacity(), n);
                }
            }
            return;
        }
        unwritten.incrementAndGet();
        try {
            queue.put(p);
        } catch (InterruptedException e) {
            unwritten.decrementAndGet();
            Thread.currentThread().interrupt();
            log.warn("Interrupted while queueing an audit record: {} {}", r.action(), r.target());
        }
    }

    private void writeLoop() {
        List<Pending> batch = new ArrayList<>(BATCH);
        while (!closed || !queue.isEmpty()) {
            try {
                Pending first = queue.poll(200, TimeUnit.MILLISECONDS);
                if (first == null) continue;
                batch.add(first);
                queue.drainTo(batch, BATCH - 1);
                write(batch);
            } catch (InterruptedException e) {
                if (!closed) continue;
            } catch (RuntimeException e) { // boundary: the writer never dies
                log.warn("Audit writer failed: {}", e.toString());
            } finally {
                batch.clear();
            }
        }
    }

    private void write(List<Pending> batch) {
        List<AuditRecord> records = new ArrayList<>(batch.size());
        for (Pending p : batch) records.add(p.actorFromChat() ? p.record().withActor(actorOf(p.record().chatId())) : p.record());
        try {
            store.append(records);
        } finally {
            unwritten.addAndGet(-batch.size());
        }
    }

    private String actorOf(String chatId) {
        if (options.actorOfChat() == null) return null;
        synchronized (actors) {
            if (actors.containsKey(chatId)) return actors.get(chatId);
        }
        String actor;
        try {
            actor = cut(options.actorOfChat().apply(chatId), MAX_FIELD);
        } catch (RuntimeException e) { // boundary: host lookup; the record is kept without actor
            log.debug("Audit: no user for chat {}: {}", chatId, e.toString());
            return null;
        }
        synchronized (actors) {
            actors.put(chatId, actor);
        }
        return actor;
    }

    /** One retention pass; never throws. */
    public void sweep() {
        if (options.retentionDays() <= 0) return;
        try {
            Instant cutoff = Instant.now(options.clock()).minus(Duration.ofDays(options.retentionDays()));
            int n = store.purgeBefore(cutoff);
            if (n > 0) log.info("Audit retention: {} records older than {} removed", n, cutoff);
        } catch (RuntimeException e) { // boundary: the schedule goes on
            log.warn("Audit retention failed: {}", e.toString());
        }
    }

    /** Waits until the queue is written (at most {@code timeout}); for tests and shutdown. */
    public boolean flush(Duration timeout) {
        long end = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < end) {
            if (unwritten.get() == 0) return true;
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return unwritten.get() == 0;
    }

    /** Writes what is queued (up to 10 s), then stops the writer and the sweep. The store stays open. */
    @Override
    public void close() {
        if (closed) return;
        closed = true;
        if (retention != null) retention.shutdownNow();
        try {
            writer.join(10_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (!queue.isEmpty()) log.warn("Audit writer stopped with {} records not written", queue.size());
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = n.get(field);
        return v == null || v.isNull() ? null : v.asText();
    }

    static String cut(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }
}
