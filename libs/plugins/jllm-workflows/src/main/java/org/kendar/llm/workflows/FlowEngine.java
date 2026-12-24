package org.kendar.llm.workflows;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Walks a flow: the engine, not the model, decides the order. Chaining of results, retries, turning points,
 * questions, the error handler, and stopping and resuming live here.
 *
 * <p>Resuming works by walking the flow again over the run's journal: a step already journaled returns its recorded
 * result without executing, a decision returns its recorded outcome, a question its recorded answer. The walk is
 * deterministic, so it reaches the first unanswered question again and stops there.
 *
 * <p>Concurrency: the calls that walk or change one run (proceed, answer, request, expiry, recovery) hold a lock per run
 * id, so one run is never walked twice at once in this process. A cancel does not wait for that lock: it writes the
 * cancelled state at once, and the walk stops before its next step (or at its next save) without overwriting it. No
 * walk ever overwrites a run that ended.
 */
public final class FlowEngine {
    private static final int MAX_STEP_EXECUTIONS = 1000;

    public enum Status { COMPLETED, FAILED, WAITING, CANCELLED }

    /** One line of the flow history. */
    public record Event(Instant at, String step, String kind, String detail, JsonNode data) {
    }

    public record RunResult(String runId, Status status, JsonNode result, JsonNode error, List<Event> history,
                            Map<String, String> decisions, FlowContext context, Question pending) {
    }

    /** Result of delivering a customer request: which run took it, what was done, the helper's answer if any. */
    public record RequestOutcome(String handledBy, String action, JsonNode answer, RunResult run) {
    }

    private record Finish(String outcome, JsonNode result, String retryStep) {
    }


    private final Registry registry;
    /** The store as given; only {@link #cancel} writes to it directly. */
    private final RunStore raw;
    /** The store every walk and answer writes through: it never overwrites a run that ended (see {@link Guarded}). */
    private final RunStore store;
    private final FlowLibrary library;
    private final FlowRequests requests;
    /** One lock per run id while someone holds it: walks, answers, requests and expiry of one run go one at a time. */
    private final ConcurrentHashMap<String, RunLock> locks = new ConcurrentHashMap<>();
    /** Short locks for the check-then-write of a save and of a cancel; never held while a step runs. */
    private final Object[] saveLocks = new Object[64];
    private volatile RunNodes nodes = RunNodes.SINGLE;
    private volatile Function<String, Set<String>> rolesOf;

    public FlowEngine(Registry registry, RunStore store, FlowLibrary library) {
        this.registry = registry;
        this.raw = store;
        this.store = new Guarded();
        this.library = library;
        for (int i = 0; i < saveLocks.length; i++) saveLocks[i] = new Object();
        this.requests = new FlowRequests(registry, this.store, this::cancel, rec -> execute(rec, true));
    }

    /** The processes sharing the store; {@link RunNodes#SINGLE} unless set. */
    public FlowEngine nodes(RunNodes nodes) {
        this.nodes = nodes;
        return this;
    }

    public RunNodes nodes() {
        return nodes;
    }

    /**
     * The roles of a user, recorded in a run at each call of its owner (start, answer) so a walk the host starts later
     * (expiry, recovery) can use them; null: none recorded.
     */
    public FlowEngine rolesOf(Function<String, Set<String>> rolesOf) {
        this.rolesOf = rolesOf;
        return this;
    }

    private void stampOwner(RunRecord rec) {
        Function<String, Set<String>> f = rolesOf;
        Set<String> roles = f == null ? null : f.apply(rec.user);
        if (roles == null) return;
        ArrayNode a = Json.M.createArrayNode();
        new java.util.TreeSet<>(roles).forEach(a::add);
        rec.ownerRoles = a;
    }

    private static boolean ended(String status) {
        return RunRecord.COMPLETED.equals(status) || RunRecord.FAILED.equals(status)
                || RunRecord.CANCELLED.equals(status);
    }

    private Object saveLock(String runId) {
        return saveLocks[Math.floorMod(runId.hashCode(), saveLocks.length)];
    }

    /** Writes a run unless it ended in the store meanwhile (cancelled) or was removed: then the writer stops. */
    private final class Guarded implements RunStore {
        @Override
        public void save(RunRecord run) {
            synchronized (saveLock(run.runId)) {
                Optional<RunRecord> cur = raw.load(run.runId);
                if (cur.isEmpty() && run.persisted) throw new StepRunner.RunEnded(run.runId, "removed");
                if (cur.isPresent() && ended(cur.get().status)) throw new StepRunner.RunEnded(run.runId, cur.get().status);
                raw.save(run);
                run.persisted = true;
            }
        }

        @Override
        public Optional<RunRecord> load(String runId) {
            return raw.load(runId);
        }

        @Override
        public List<RunRecord> list(String user) {
            return raw.list(user);
        }

        @Override
        public List<RunRecord> listAll() {
            return raw.listAll();
        }

        @Override
        public void delete(String runId) {
            synchronized (saveLock(runId)) {
                raw.delete(runId);
            }
        }

        @Override
        public List<RunRecord> waiting(String user) {
            return raw.waiting(user);
        }
    }

    private static final class RunLock {
        final ReentrantLock lock = new ReentrantLock();
        int holders; // changed only inside ConcurrentHashMap.compute for the run id
    }

    private RunLock enter(String runId) {
        return locks.compute(runId, (k, v) -> {
            RunLock l = v == null ? new RunLock() : v;
            l.holders++;
            return l;
        });
    }

    private void leave(String runId) {
        locks.computeIfPresent(runId, (k, v) -> --v.holders == 0 ? null : v);
    }

    /** Runs {@code body} holding the run's lock. A parent's lock may be held while a child's is taken, never the reverse. */
    private <T> T locked(String runId, Supplier<T> body) {
        RunLock l = enter(runId);
        l.lock.lock();
        try {
            return body.get();
        } finally {
            l.lock.unlock();
            leave(runId);
        }
    }

    /** As {@link #locked}, but gives up at once (returns empty) when someone in this process holds the run. */
    private <T> Optional<T> tryLocked(String runId, Supplier<T> body) {
        RunLock l = enter(runId);
        if (!l.lock.tryLock()) {
            leave(runId);
            return Optional.empty();
        }
        try {
            return Optional.ofNullable(body.get());
        } finally {
            l.lock.unlock();
            leave(runId);
        }
    }

    /** In-memory store, no child flows. */
    public static FlowEngine simple(Registry registry) {
        return new FlowEngine(registry, new RunStore.Memory(), FlowLibrary.empty());
    }

    public RunStore store() {
        return store;
    }

    public RunResult run(FlowDef flow, JsonNode input, String user) {
        return run(flow, input, user, Map.of());
    }

    /**
     * @param recorded decisions of an earlier run of the same flow, keyed {@code step#occurrence}; a recorded decision
     *                 is reused instead of asking the chooser again
     */
    public RunResult run(FlowDef flow, JsonNode input, String user, Map<String, String> recorded) {
        return execute(prepare(flow, input, user, recorded), false);
    }

    /** Checks and stores a new run (status pending) without walking it; {@link #proceed} does the walking. */
    public RunRecord prepare(FlowDef flow, JsonNode input, String user, Map<String, String> recorded) {
        List<String> problems = FlowValidator.check(flow, registry);
        if (!problems.isEmpty()) {
            throw new FlowException(FlowException.Kind.INVALID_FLOW, "Flow '" + flow.name() + "' is invalid: " + problems);
        }
        List<String> childProblems = FlowLibrary.checkChildren(flow, library, user);
        if (!childProblems.isEmpty()) {
            throw new FlowException(FlowException.Kind.INVALID_FLOW,
                    "Flow '" + flow.name() + "' has bad children: " + childProblems);
        }
        FlowDef snap = flow.snapshot(); // edits of the original never disturb this run
        RunRecord rec = new RunRecord(UUID.randomUUID().toString(), user, snap.doc(),
                input == null ? Json.M.createObjectNode() : input);
        rec.maxDepth = flow.limit("depth", null, FlowDef.DEFAULT_DEPTH); // the started flow decides for the chain
        rec.chain.add(flow.scope() + "/" + flow.name());
        recorded.forEach(rec.decisions::put);
        rec.pinned = currentSettings();
        rec.node = nodes.nodeId();
        stampOwner(rec);
        store.save(rec);
        return rec;
    }

    private ObjectNode currentSettings() {
        ObjectNode o = Json.M.createObjectNode();
        new java.util.TreeMap<>(registry.settings()).forEach(o::put);
        return o;
    }

    /** Differences of the pinned settings from the current ones, {pinned, current} by name; null when none. */
    private ObjectNode driftOf(ObjectNode pinned, ObjectNode current) {
        ObjectNode d = Json.M.createObjectNode();
        java.util.TreeSet<String> names = new java.util.TreeSet<>();
        pinned.fieldNames().forEachRemaining(names::add);
        current.fieldNames().forEachRemaining(names::add);
        for (String n : names) {
            String p = pinned.has(n) ? pinned.get(n).asText() : null;
            String c = current.has(n) ? current.get(n).asText() : null;
            if (java.util.Objects.equals(p, c)) continue;
            ObjectNode e = d.putObject(n);
            if (p == null) e.putNull("pinned"); else e.put("pinned", p);
            if (c == null) e.putNull("current"); else e.put("current", c);
        }
        return d.isEmpty() ? null : d;
    }

    /**
     * Records the answer of a waiting run (or of the child it waits for) and marks it running, without walking it;
     * {@link #proceed} does the walking. A refused answer throws and leaves the question open.
     */
    public void accept(String runId, JsonNode answer, String by) {
        locked(runId, () -> {
            RunRecord rec = requests.waitingRun(runId);
            if (rec.pending.has("childRunId")) {
                accept(rec.pending.get("childRunId").asText(), answer, by);
                return null;
            }
            FlowRequests.storeAnswer(rec, answer, by);
            rec.status = RunRecord.RUNNING;
            stampOwner(rec);
            store.save(rec);
            return null;
        });
    }

    /** Walks a run made by {@link #prepare} or {@link #accept}; for a run waiting on a child, the child that was accepted. */
    public void proceed(String runId) {
        RunRecord rec = store.load(runId).orElseThrow(() -> new FlowException(FlowException.Kind.INVALID_FLOW,
                "Unknown run " + runId));
        while (RunRecord.WAITING.equals(rec.status) && rec.pending != null && rec.pending.has("childRunId")) {
            rec = store.load(rec.pending.get("childRunId").asText()).orElse(null);
            if (rec == null) return;
        }
        walkIf(rec.runId, r -> RunRecord.PENDING.equals(r.status) || RunRecord.RUNNING.equals(r.status), r -> { });
    }

    /**
     * Under the run's lock, reads it again and walks it when {@code when} still holds, after {@code before} changed it;
     * then continues the parent that waits for it. Returns null when the run was not walked.
     */
    private RunResult walkIf(String runId, Predicate<RunRecord> when, java.util.function.Consumer<RunRecord> before) {
        RunRecord[] walked = new RunRecord[1];
        RunResult res = locked(runId, () -> {
            RunRecord rec = store.load(runId).orElse(null);
            if (rec == null || !when.test(rec)) return null;
            before.accept(rec);
            walked[0] = rec;
            return walk(rec);
        });
        if (walked[0] != null) continueParent(walked[0]);
        return res;
    }

    /**
     * Gives the answer of a waiting run and continues it. A refused answer throws and leaves the question open.
     *
     * @param by who gave the answer; recorded in the history
     */
    public RunResult resume(String runId, JsonNode answer, String by) {
        return resume(runId, answer, by, true);
    }

    private RunResult resume(String runId, JsonNode answer, String by, boolean propagate) {
        RunRecord[] walked = new RunRecord[1];
        RunResult res = locked(runId, () -> {
            RunRecord rec = requests.waitingRun(runId);
            if (rec.pending.has("childRunId")) { // waiting propagates upward: the answer belongs to the child
                resume(rec.pending.get("childRunId").asText(), answer, by, false);
            } else {
                FlowRequests.storeAnswer(rec, answer, by);
            }
            stampOwner(rec);
            walked[0] = rec;
            return walk(rec);
        });
        if (propagate) continueParent(walked[0]);
        return res;
    }

    private static boolean overdue(RunRecord r, long nowMs) {
        return RunRecord.WAITING.equals(r.status) && r.pending != null && r.pending.has("deadline")
                && r.pending.get("deadline").asLong() <= nowMs
                && !r.pending.has("childRunId"); // the child that waits is expired on its own
    }

    /** Ends every waiting run whose waiting time has passed: the step takes its timeout path or fails. */
    public List<RunResult> expire(long nowMs) {
        List<RunResult> out = new ArrayList<>();
        for (RunRecord r : store.listAll()) {
            if (!overdue(r, nowMs)) continue;
            RunResult res = walkIf(r.runId, cur -> overdue(cur, nowMs), cur -> {
                ObjectNode a = Json.M.createObjectNode();
                a.put("timeout", true);
                cur.answers.set(cur.pending.path("key").asText(), a);
            });
            if (res != null) out.add(res);
        }
        return out;
    }

    /**
     * Continues the runs a stopped process left pending or running, the deepest child first (a parent then finds its
     * child ended or waiting). A step that was executing when the process stopped is handled by the walk (see
     * {@link Run#interrupted}). A run this process is walking now is skipped.
     *
     * @param take which of those runs to continue (by their {@code node})
     */
    public List<RunResult> recover(Predicate<RunRecord> take) {
        List<RunResult> out = new ArrayList<>();
        Predicate<RunRecord> open = r -> (RunRecord.PENDING.equals(r.status) || RunRecord.RUNNING.equals(r.status))
                && take.test(r);
        List<RunRecord> found = store.listAll().stream().filter(open)
                .sorted(Comparator.comparingInt((RunRecord r) -> r.depth).reversed()).toList();
        for (RunRecord r : found) {
            RunRecord[] walked = new RunRecord[1];
            try {
                tryLocked(r.runId, () -> {
                    RunRecord cur = store.load(r.runId).orElse(null);
                    if (cur == null || !open.test(cur)) return null;
                    walked[0] = cur;
                    return walk(cur);
                }).ifPresent(out::add);
                if (walked[0] != null) continueParent(walked[0]);
            } catch (RuntimeException e) { // boundary: one broken run does not keep the others from going on
                System.getLogger(FlowEngine.class.getName()).log(System.Logger.Level.ERROR,
                        "flow run " + r.runId + " could not be recovered: " + e, e);
            }
        }
        return out;
    }

    /**
     * Cancelling is its own end state; it does not go through the error handler. It does not wait for a walk in
     * progress: the walk sees the cancellation before its next step (or at its next save) and stops.
     */
    public void cancel(String runId) {
        RunRecord rec;
        synchronized (saveLock(runId)) {
            rec = raw.load(runId).orElseThrow(() -> new FlowException(FlowException.Kind.INVALID_FLOW,
                    "Unknown run " + runId));
            if (ended(rec.status)) return;
            rec.status = RunRecord.CANCELLED;
            rec.endedAt = System.currentTimeMillis();
            rec.pending = null;
            raw.save(rec);
        }
        rec.children.fields().forEachRemaining(c -> cancel(c.getValue().asText())); // cancelling a parent cancels below
    }

    /**
     * Delivers a customer request to the innermost waiting run that accepts this kind at its current stage, then
     * upward. Kinds nobody accepts go to a question-only helper if declared, else are refused.
     */
    public RequestOutcome request(String runId, String kind, JsonNode payload, String by) {
        return locked(runId, () -> requests.request(runId, kind, payload, by));
    }

    /** @param propagate when the run ends or changes while a parent waits for it, continue the parent too */
    private RunResult execute(RunRecord rec, boolean propagate) {
        RunResult res = locked(rec.runId, () -> walk(rec));
        if (propagate) continueParent(rec);
        return res;
    }

    /** Stops a walk whose run ended in the store (cancelled) or was removed since it was read. */
    private void checkOpen(RunRecord rec) {
        Optional<RunRecord> cur = raw.load(rec.runId);
        if (cur.isEmpty()) {
            if (rec.persisted) throw new StepRunner.RunEnded(rec.runId, "removed");
        } else if (ended(cur.get().status)) {
            throw new StepRunner.RunEnded(rec.runId, cur.get().status);
        }
    }

    /** The parent that waits for {@code child} goes on; taken after the child's lock is let go. */
    private void continueParent(RunRecord child) {
        if (child.parentRunId == null) return;
        walkIf(child.parentRunId, p -> RunRecord.WAITING.equals(p.status), p -> { });
    }

    /** Walks a run; the caller holds its lock. A run that ended in the store (cancelled) is not walked again. */
    private RunResult walk(RunRecord rec) {
        FlowDef flow = FlowDef.parse(rec.flow.toString());
        Run r = new Run(rec, flow);
        try {
            rec.status = RunRecord.RUNNING;
            rec.node = nodes.nodeId();
            store.save(rec); // visible as running while the walk (a model call can take minutes) is in progress
            RunResult res = r.go();
            rec.inStep = null; // a marker the walk never reached again (a redirect took another path) is void
            store.save(rec);
            return res;
        } catch (StepRunner.RunEnded e) { // cancelled (or removed) meanwhile: the stored state stays as it is
            return r.result(Status.CANCELLED, null, null, null);
        }
    }

    private final class Run {
        final RunRecord rec;
        final FlowDef flow;
        final FlowContext ctx;
        final StepRunner runner;
        final Map<String, Integer> occurrences = new LinkedHashMap<>();
        final List<Event> history = new ArrayList<>();
        int executions;
        String curStep = "";

        Run(RunRecord rec, FlowDef flow) {
            this.rec = rec;
            this.flow = flow;
            this.ctx = new FlowContext(rec.runId, rec.user, rec.input);
            this.ctx.requests(rec.requestData);
            this.runner = new StepRunner(registry, store, library, rec, flow, ctx, this::log,
                    child -> FlowEngine.this.execute(child, false));
        }

        void log(String step, String kind, String detail, JsonNode data) {
            history.add(new Event(Instant.now(), step, kind, detail, data));
            // progress is visible while the run walks, not only at its end
            rec.history = historyNode();
            store.save(rec);
        }

        RunResult go() {
            String startAt = rec.redirectTo != null ? rec.redirectTo : flow.start();
            String mainPrefix = rec.epoch > 0 ? "r" + rec.epoch + ":" : "";
            int handlerRetries = 0;
            int handlerRetryLimit = flow.handler().path("retryLimit").asInt(FlowDef.DEFAULT_RETRIES);
            log("", "start", flow.name(), ctx.input());
            ObjectNode current = currentSettings();
            if (rec.pinned == null) rec.pinned = current; // a run stored before settings were pinned
            rec.drift = driftOf(rec.pinned, current);
            if (rec.drift != null) {
                log("", "settings-drift", "settings differ from those the run started with", rec.drift);
                if ("fail".equals(flow.doc().path("onSettingsDrift").asText("warn"))) {
                    ObjectNode err = Json.M.createObjectNode();
                    err.put("step", "").put("kind", FlowException.Kind.LIMIT.name())
                            .put("message", "The settings changed since the run started (onSettingsDrift: fail)");
                    err.set("drift", rec.drift);
                    return done(Status.FAILED, null, err);
                }
            }
            for (JsonNode q : rec.requests) log("", "request", q.path("kind").asText() + " " + q.path("outcome").asText(), q);
            while (true) {
                try {
                    Finish f = walk(flow.steps(), startAt, mainPrefix);
                    log("", "completed", "", f.result());
                    return done(Status.COMPLETED, f.result(), null);
                } catch (StepRunner.WaitSignal w) {
                    return waiting(w);
                } catch (StepRunner.StepFailure sf) {
                    ObjectNode err = errorNode(sf);
                    log(sf.step, "error", sf.error.kind() + ": " + sf.error.getMessage(), err);
                    ctx.error(err);
                    Finish h;
                    try {
                        h = walk(flow.handler().path("steps"), flow.handler().path("start").asText(), "h:");
                    } catch (StepRunner.WaitSignal w) {
                        return waiting(w);
                    } catch (StepRunner.StepFailure hf) {
                        ObjectNode both = errorNode(hf);
                        both.set("original", err);
                        log(hf.step, "handler-error", hf.error.getMessage(), both);
                        return done(Status.FAILED, null, both);
                    }
                    log("", "handler", h.outcome(), h.result());
                    switch (h.outcome()) {
                        case "recovered" -> {
                            ObjectNode res = Json.M.createObjectNode();
                            res.put("recovered", true);
                            res.set("value", h.result());
                            ctx.error(null);
                            return done(Status.COMPLETED, res, null);
                        }
                        case "retry" -> {
                            if (++handlerRetries > handlerRetryLimit) {
                                ObjectNode lim = errorNode(sf);
                                lim.put("limit", "handler retries (" + handlerRetryLimit + ")");
                                log(sf.step, "limit", "handler retry limit hit", lim);
                                return done(Status.FAILED, null, lim);
                            }
                            ctx.error(null);
                            startAt = h.retryStep();
                        }
                        default -> {
                            return done(Status.FAILED, null, err);
                        }
                    }
                }
            }
        }

        RunResult waiting(StepRunner.WaitSignal w) {
            rec.status = RunRecord.WAITING;
            rec.pending = w.question.toJson();
            if (w.deadline > 0) rec.pending.put("deadline", w.deadline);
            if (w.childRunId != null) rec.pending.put("childRunId", w.childRunId);
            rec.pending.put("stage", curStep);
            log("", "waiting", w.question.key(), rec.pending);
            return result(Status.WAITING, null, null, w.question);
        }

        RunResult done(Status s, JsonNode result, JsonNode error) {
            rec.status = s == Status.COMPLETED ? RunRecord.COMPLETED : RunRecord.FAILED;
            rec.result = result;
            rec.error = error;
            rec.endedAt = System.currentTimeMillis();
            rec.pending = null;
            return result(s, result, error, null);
        }

        ArrayNode historyNode() {
            ArrayNode h = Json.M.createArrayNode();
            for (Event e : history) {
                ObjectNode o = h.addObject();
                o.put("at", e.at().toString()).put("step", e.step()).put("kind", e.kind()).put("detail", e.detail());
                if (e.data() != null) o.set("data", e.data());
            }
            return h;
        }

        RunResult result(Status s, JsonNode result, JsonNode error, Question pending) {
            rec.history = historyNode();
            Map<String, String> d = new LinkedHashMap<>();
            rec.decisions.fields().forEachRemaining(e -> d.put(e.getKey(), e.getValue().asText()));
            return new RunResult(ctx.runId(), s, result, error, List.copyOf(history), d, ctx, pending);
        }

        ObjectNode errorNode(StepRunner.StepFailure f) {
            ObjectNode e = Json.M.createObjectNode();
            e.put("step", f.step).put("kind", f.error.kind().name()).put("message", f.error.getMessage());
            e.put("attempts", f.attempts);
            if (f.error.getCause() != null) e.put("cause", String.valueOf(f.error.getCause()));
            return e;
        }

        StepRunner.StepFailure failureFrom(JsonNode f) {
            FlowException fe = new FlowException(FlowException.Kind.valueOf(f.path("kind").asText()),
                    f.path("message").asText());
            return new StepRunner.StepFailure(f.path("step").asText(), fe, f.path("attempts").asInt());
        }

        Finish walk(JsonNode steps, String start, String prefix) {
            String cur = start;
            while (true) {
                checkOpen(rec); // between steps: a run cancelled meanwhile goes no further
                if (++executions > MAX_STEP_EXECUTIONS) {
                    throw new StepRunner.StepFailure(cur, new FlowException(FlowException.Kind.LIMIT,
                            "More than " + MAX_STEP_EXECUTIONS + " step executions; the flow loops"), 0);
                }
                JsonNode s = steps.path(cur);
                String type = s.path("type").asText();
                if (type.equals("finish")) {
                    final String at = cur;
                    JsonNode res = runner.guard(cur, () -> s.has("resultFrom")
                            ? runner.resolve(s.get("resultFrom").asText()) : runner.render(s.path("result")));
                    log(at, "finish", s.path("outcome").asText(""), res);
                    return new Finish(s.path("outcome").asText("completed"), res, s.path("retryStep").asText(null));
                }
                curStep = cur;
                int occ = occurrences.merge(prefix + cur, 1, Integer::sum);
                String key = prefix + cur + "#" + occ;
                runner.askedInStep.clear();
                final String at = cur;
                if (type.equals("decide")) {
                    cur = decide(at, key, s);
                    continue;
                }
                if (type.equals("ask")) {
                    String next = ask(at, key, s);
                    cur = next;
                    continue;
                }
                JsonNode out;
                if (rec.results.has(key)) {
                    out = rec.results.get(key);
                    log(at, type, "replayed", out);
                } else if (rec.failures.has(key)) {
                    throw failureFrom(rec.failures.get(key));
                } else {
                    interrupted(at, key, type);
                    rec.inStep = Json.M.createObjectNode().put("key", key).put("step", at).put("type", type);
                    try {
                        store.save(rec); // the marker is stored before the step starts
                        out = runner.runStep(at, key, s);
                    } catch (StepRunner.StepFailure sf) {
                        rec.failures.set(key, errorNode(sf));
                        throw sf;
                    } finally {
                        rec.inStep = null; // ended, failed or waiting: the step is no longer executing
                    }
                    rec.results.set(key, out);
                    log(at, type, "", out);
                }
                ctx.putResult(at, out);
                cur = s.path("next").asText();
            }
        }

        /**
         * A step that was executing when the process stopped (its marker is still stored, with no result or failure).
         * Actions (which get {@code idempotencyKey()} for this), checklists (which keep their ticks) and child calls
         * (whose child run is continued on its own) run again. A model task may have called tools with effects outside
         * the run, so it is not run again: it fails with an {@code INTERRUPTED} error and the error handler decides
         * ({@code retry} runs it again).
         */
        void interrupted(String id, String key, String type) {
            if (rec.inStep == null || !key.equals(rec.inStep.path("key").asText())) return;
            rec.inStep = null;
            if (!type.equals("task")) {
                log(id, "interrupted", "the process stopped during the step; it runs again", null);
                return;
            }
            log(id, "interrupted", "the process stopped during the step; it may have had effects and is not run again",
                    null);
            StepRunner.StepFailure sf = new StepRunner.StepFailure(id, new FlowException(FlowException.Kind.INTERRUPTED,
                    "Step '" + id + "' was interrupted when the process stopped; it may have had effects, so it was not"
                            + " run again"), 1);
            rec.failures.set(key, errorNode(sf));
            throw sf;
        }

        String ask(String id, String key, JsonNode s) {
            List<Question.Option> opts = new ArrayList<>();
            s.path("options").fields().forEachRemaining(e -> opts.add(new Question.Option(e.getKey(), e.getValue().asText())));
            Question q = runner.guard(id, () -> FlowRequests.buildQuestion(ctx, key, s, opts));
            JsonNode a = runner.guard(id, () -> runner.answerFor(key, id, s, q));
            if (a == null) return timeoutTarget(id, s, key);
            ctx.putResult(id, a.path("value"));
            rec.results.set(key, a.path("value"));
            log(id, "answer", "by " + a.path("by").asText(), a.path("value"));
            return s.path("next").asText();
        }

        String timeoutTarget(String id, JsonNode s, String key) {
            log(id, "timeout", key, null);
            if (s.has("onTimeout")) return s.get("onTimeout").asText();
            throw new StepRunner.StepFailure(id, new FlowException(FlowException.Kind.TIMEOUT,
                    "Step '" + id + "' waited too long and has no timeout path"), 1);
        }


        String decide(String id, String key, JsonNode s) {
            JsonNode outcomes = s.path("outcomes");
            String by = s.path("by").asText();
            String question = runner.guard(id, () -> ctx.render(s.path("question").asText("")));
            String outcome;
            String decidedBy = by;
            JsonNode detail = rec.decisionDetails.get(key);
            if (rec.decisions.has(key)) { // replay: never ask again
                outcome = rec.decisions.get(key).asText();
                decidedBy = rec.deciders.has(key) ? rec.deciders.get(key).asText() : "recorded";
            } else {
                String raw;
                if (by.equals("user")) {
                    List<Question.Option> opts = new ArrayList<>();
                    outcomes.fieldNames().forEachRemaining(o -> opts.add(new Question.Option(o, o)));
                    Question q = runner.guard(id, () -> FlowRequests.buildQuestion(ctx, key, withKind(s), opts));
                    JsonNode a = runner.guard(id, () -> runner.answerFor(key, id, s, q));
                    if (a == null) return timeoutTarget(id, s, key);
                    String valid = a.path("value").asText();
                    raw = valid;
                    decidedBy = "user:" + a.path("by").asText();
                } else if (by.equals("java")) {
                    Registry.Choice c = runner.guard(id, () -> runner.javaChoose(id, key, s));
                    raw = c.outcome();
                    detail = c.detail();
                } else {
                    raw = runner.guard(id, () -> runner.llmChoose(s, question));
                }
                outcome = raw == null ? "" : raw.trim();
            }
            String target = outcomes.has(outcome) ? outcomes.get(outcome).asText() : null;
            if (target == null) {
                if (s.has("default")) {
                    log(id, "decision-invalid", "'" + outcome + "' is not declared; using default", null);
                    target = s.get("default").asText();
                    outcome = "default";
                } else {
                    final String bad = outcome;
                    throw new StepRunner.StepFailure(id, new FlowException(FlowException.Kind.CHOOSER,
                            "Chooser returned '" + bad + "', not one of " + StepRunner.names(outcomes)), 1);
                }
            }
            rec.decisions.put(key, outcome);
            if (!rec.deciders.has(key)) rec.deciders.put(key, decidedBy);
            if (detail != null && !rec.decisionDetails.has(key)) rec.decisionDetails.set(key, detail);
            ctx.addDecision(new FlowContext.Decision(id, question, outcome, decidedBy,
                    detail == null ? Json.M.createObjectNode() : detail));
            ObjectNode d = Json.M.createObjectNode();
            d.put("outcome", outcome).put("decidedBy", decidedBy).put("target", target);
            if (detail != null) d.set("detail", detail);
            log(id, "decision", question, d);
            return target;
        }

        JsonNode withKind(JsonNode s) {
            ObjectNode c = s.deepCopy();
            c.put("kind", "single");
            return c;
        }

    }

    /** Convenience for tests and callers: the history as one line per event. */
    public static List<String> lines(RunResult r) {
        List<String> out = new ArrayList<>();
        for (Event e : r.history()) out.add(e.step() + ":" + e.kind() + (e.detail().isEmpty() ? "" : " " + e.detail()));
        return out;
    }
}