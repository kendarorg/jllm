package org.kendar.llm.audit;

import com.fasterxml.jackson.databind.JsonNode;
import org.kendar.llm.harness.audit.AuditHead;
import org.kendar.llm.harness.audit.AuditRecord;
import org.kendar.llm.harness.audit.AuditStore;
import org.kendar.llm.harness.audit.AuditWriteException;
import org.kendar.llm.harness.hooks.HookContext;
import org.kendar.llm.harness.hooks.HookEvent;
import org.kendar.llm.harness.hooks.HookResult;
import org.kendar.llm.harness.plugin.HarnessPlugin;
import org.kendar.llm.harness.plugin.PluginDescriptor;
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
 * With {@link OnWriteFailure#LOG} (the default) the hooks only queue the record; one writer thread appends batches to
 * the store, and a failed write is logged and counted by the store. A full queue blocks the caller
 * ({@link OnFull#BLOCK}, the default) or drops the record, counted in {@link #dropped()} and logged at WARN
 * ({@link OnFull#DROP}). With {@link OnWriteFailure#FAIL} the hook writes the record itself, before it returns, and a
 * failed write denies the event (see {@link OnWriteFailure#FAIL} for what that stops). The actor of a chat event is the
 * chat's user. With a retention of N days, records older than N days are purged once a day. With an anchor interval,
 * the chain head is recorded as an {@link AuditHead#ANCHOR} record at that interval ({@link #anchor()}).
 */
public final class AuditPlugin implements HarnessPlugin, AutoCloseable {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AuditPlugin.class);

    /** Longest tool argument text kept with {@link Options#toolArgs()}. */
    public static final int MAX_ARGS = 1000;
    /** Longest actor, action, target, node or chat id kept. */
    public static final int MAX_FIELD = 255;
    /** Longest detail kept. */
    public static final int MAX_DETAIL = 2000;
    /** The reason of an event denied by a failed write: nothing about the store, the model may read it. */
    public static final String DENIED = "The audit trail could not be written: the operation is refused";
    private static final int BATCH = 256;

    /** What a hook does when the queue is full. */
    public enum OnFull {
        /** Wait for room: nothing is lost, a stuck store slows the caller. */
        BLOCK,
        /** Drop the record, count it and log a warning. */
        DROP
    }

    /** What a failed write of a record does to the operation that raised it. */
    public enum OnWriteFailure {
        /** Queue the record and go on; the writer logs a failed write and the store counts it. */
        LOG,
        /**
         * Write the record in the hook, before the operation goes on, and deny the event when the write fails (fail
         * closed). {@code PRE_AGENT}: the run does not start. {@code POST_TOOL}: the tool already ran; its result is
         * replaced by an error, so the model never sees an output that is not in the trail. {@code AUDIT} and
         * {@code ROLE_CHANGED}: the host code that raised the event fails (the request answers with an error); a change
         * made before the event stays made. {@code POST_AGENT}: the run is over; the failure is only logged and
         * counted. The queue settings do not apply.
         */
        FAIL
    }

    /**
     * @param queueCapacity  records waiting for the writer, at least 1
     * @param onFull         what a full queue does
     * @param onWriteFailure what a failed write does
     * @param toolArgs       record the arguments of tool calls (cut to {@value #MAX_ARGS} characters)
     * @param retentionDays  days records are kept; 0 = forever
     * @param anchorInterval how often the chain head is anchored; zero = never
     * @param node           the name of this server, written in each record; may be null
     * @param actorOfChat    chat id to the user of the chat (null when unknown); may be null
     * @param clock          time of the records and of retention
     */
    public record Options(int queueCapacity, OnFull onFull, OnWriteFailure onWriteFailure, boolean toolArgs,
                          int retentionDays, Duration anchorInterval, String node, Function<String, String> actorOfChat,
                          Clock clock) {
        public Options {
            if (queueCapacity < 1) throw new IllegalArgumentException("queueCapacity must be at least 1");
            if (retentionDays < 0) throw new IllegalArgumentException("retentionDays must be 0 or more");
            Objects.requireNonNull(onFull, "onFull");
            Objects.requireNonNull(onWriteFailure, "onWriteFailure");
            Objects.requireNonNull(anchorInterval, "anchorInterval");
            if (anchorInterval.isNegative()) throw new IllegalArgumentException("anchorInterval must be 0 or more");
            Objects.requireNonNull(clock, "clock");
        }

        /**
         * 10000 records, block, log write failures, no arguments, 365 days, an anchor every 15 minutes, no node, no
         * chat users, the system clock.
         */
        public static Options defaults() {
            return new Options(10_000, OnFull.BLOCK, OnWriteFailure.LOG, false, 365, Duration.ofMinutes(15), null, null,
                    Clock.systemUTC());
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
    /** The writer thread ({@link OnWriteFailure#LOG}); null when the hooks write. */
    private final Thread writer;
    /** Serialises the writes made by the hooks ({@link OnWriteFailure#FAIL}), so they do not race on the chain end. */
    private final Object writeLock = new Object();
    private final ScheduledExecutorService schedule;
    /** The record id the last anchor named. */
    private volatile String lastAnchored;
    private final Map<String, String> actors = new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> e) {
            return size() > 1000;
        }
    };
    private volatile boolean closed;
    private volatile long lastDropWarn;

    /**
     * Starts the writer thread ({@link OnWriteFailure#LOG}), the daily retention sweep when records do not live forever
     * and the anchoring when it has an interval.
     */
    public AuditPlugin(AuditStore store, Options options) {
        this.store = Objects.requireNonNull(store, "store");
        this.options = Objects.requireNonNull(options, "options");
        this.queue = new ArrayBlockingQueue<>(options.queueCapacity());
        if (options.onWriteFailure() == OnWriteFailure.LOG) {
            this.writer = new Thread(this::writeLoop, "jllm-audit-writer");
            writer.setDaemon(true);
            writer.start();
        } else {
            this.writer = null;
        }
        boolean anchors = !options.anchorInterval().isZero();
        if (options.retentionDays() > 0 || anchors) {
            schedule = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "jllm-audit-schedule");
                t.setDaemon(true);
                return t;
            });
            if (options.retentionDays() > 0) {
                schedule.scheduleWithFixedDelay(this::sweep, 1, Duration.ofDays(1).toMinutes(), TimeUnit.MINUTES);
            }
            if (anchors) {
                long ms = Math.max(1, options.anchorInterval().toMillis());
                schedule.scheduleWithFixedDelay(this::anchor, ms, ms, TimeUnit.MILLISECONDS);
            }
        } else {
            schedule = null;
        }
    }

    @Override
    public String id() {
        return "audit";
    }

    @Override
    public PluginDescriptor describe() {
        return PluginDescriptor.of("Records who did what: runs, tool calls, approvals, sign-ins and administrator "
                + "changes, in a chained audit trail.");
    }

    @Override
    public void install(PluginRegistrar r) {
        // published so a metrics plugin can count the records the store failed to write ({@link AuditStore#failures})
        if (r.services().lookup(AuditStore.class).isEmpty()) r.services().publish(AuditStore.class, store);
        r.hook(HookEvent.AUDIT, c -> submit(audit(c)));
        r.hook(HookEvent.ROLE_CHANGED, c -> submit(roleChanged(c)));
        r.hook(HookEvent.POST_TOOL, c -> submit(tool(c)));
        r.hook(HookEvent.PRE_AGENT, c -> submit(run(c, "run.start", null)));
        r.hook(HookEvent.POST_AGENT, c -> submit(run(c, "run.end", c.isError() ? "error" : "ok")));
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

    private Pending audit(HookContext c) {
        JsonNode in = c.input();
        if (in == null) return null;
        String action = text(in, "action");
        return new Pending(record(text(in, "actor"), action == null ? "audit" : action, text(in, "target"),
                text(in, "detail"), text(in, "chatId") != null ? text(in, "chatId") : c.chatId()), false);
    }

    private Pending roleChanged(HookContext c) {
        JsonNode in = c.input();
        if (in == null) return null;
        String detail = "from " + text(in, "from") + " to " + text(in, "to") + "; group " + text(in, "group")
                + "; " + text(in, "reason");
        return new Pending(record("idp", "role.changed", text(in, "user"), detail, null), false);
    }

    private Pending tool(HookContext c) {
        StringBuilder detail = new StringBuilder(c.isError() ? "error" : "ok").append(", ").append(c.durationMs())
                .append(" ms");
        if (c.parent() != null) detail.append(", from ").append(c.parent().replaceFirst(":.*", ""));
        if (options.toolArgs() && c.input() != null) detail.append(", args: ").append(cut(c.input().toString(), MAX_ARGS));
        return pending(record(null, "tool.call", c.tool(), detail.toString(), c.chatId()));
    }

    private Pending run(HookContext c, String action, String detail) {
        return pending(record(null, action, c.agent() == null ? HookContext.MAIN : c.agent(), detail, c.chatId()));
    }

    /** A chat event: its actor is the chat's user. */
    private static Pending pending(AuditRecord r) {
        return new Pending(r, r.chatId() != null);
    }

    /** Queues the record ({@link OnWriteFailure#LOG}) or writes it, denying the event when that fails. */
    private HookResult submit(Pending p) {
        if (p == null) return HookResult.allow();
        if (options.onWriteFailure() == OnWriteFailure.LOG) {
            enqueue(p);
            return HookResult.allow();
        }
        try {
            writeNow(p);
            return HookResult.allow();
        } catch (RuntimeException e) { // boundary: fail closed, whatever the store threw
            log.warn("Audit record {} {} not written, the event is denied: {}", p.record().action(),
                    p.record().target(), e.getMessage());
            return HookResult.deny(DENIED);
        }
    }

    private AuditRecord record(String actor, String action, String target, String detail, String chatId) {
        return new AuditRecord(Uuids.v7String(), Instant.now(options.clock()), cut(actor, MAX_FIELD),
                cut(action, MAX_FIELD), cut(target, MAX_FIELD), cut(detail, MAX_DETAIL), cut(options.node(), MAX_FIELD),
                cut(chatId, MAX_FIELD));
    }

    // ---- queue and writer

    private void enqueue(Pending p) {
        AuditRecord r = p.record();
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
            } catch (AuditWriteException e) { // counted by the store
                log.warn("{}", e.getMessage());
            } catch (RuntimeException e) { // boundary: the writer never dies
                log.warn("Audit writer failed: {}", e.toString());
            } finally {
                batch.clear();
            }
        }
    }

    private void write(List<Pending> batch) {
        try {
            store.append(resolved(batch));
        } finally {
            unwritten.addAndGet(-batch.size());
        }
    }

    /**
     * Writes one record in the calling thread ({@link OnWriteFailure#FAIL}), one write at a time.
     *
     * @throws AuditWriteException when it is not written
     */
    private void writeNow(Pending p) {
        if (closed) throw new AuditWriteException("The audit plugin is closed");
        List<AuditRecord> records = resolved(List.of(p));
        synchronized (writeLock) {
            store.append(records);
        }
    }

    /** The records with the actor of chat events filled in. */
    private List<AuditRecord> resolved(List<Pending> batch) {
        List<AuditRecord> records = new ArrayList<>(batch.size());
        for (Pending p : batch) records.add(p.actorFromChat() ? p.record().withActor(actorOf(p.record().chatId())) : p.record());
        return records;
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

    /**
     * One anchor pass; never throws. Records the chain head as an {@link AuditHead#ANCHOR} record (actor
     * {@code system}, target the head's record id, detail its position and hash) through the same path as every other
     * record, so the systems the trail is forwarded to hold a copy of the head. Skipped when the store is empty, when
     * the head is an anchor itself (nothing new since; also what keeps several nodes from anchoring each other's
     * anchors) and when the head is the record the last anchor named (one still queued).
     */
    public void anchor() {
        try {
            AuditHead h = store.head().orElse(null);
            if (h == null || h.anchor() || h.id().equals(lastAnchored)) return;
            Pending p = new Pending(record("system", AuditHead.ANCHOR, h.id(), h.anchorDetail(), null), false);
            if (options.onWriteFailure() == OnWriteFailure.LOG) enqueue(p);
            else writeNow(p);
            lastAnchored = h.id();
        } catch (RuntimeException e) { // boundary: the schedule goes on
            log.warn("Audit anchor failed: {}", e.toString());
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

    /** Writes what is queued (up to 10 s), then stops the writer, the sweep and the anchoring. The store stays open. */
    @Override
    public void close() {
        if (closed) return;
        closed = true;
        if (schedule != null) schedule.shutdownNow();
        if (writer == null) return;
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
