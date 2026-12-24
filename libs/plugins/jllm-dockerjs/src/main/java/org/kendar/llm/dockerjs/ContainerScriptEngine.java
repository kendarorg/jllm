package org.kendar.llm.dockerjs;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.tools.HarnessTool;
import org.kendar.llm.js.CallDecision;
import org.kendar.llm.js.JsResult;
import org.kendar.llm.js.JsSettings;
import org.kendar.llm.js.ScriptEngine;
import org.kendar.llm.js.ScriptPolicy;
import org.kendar.llm.js.ScriptPolicyException;
import org.kendar.llm.js.ScriptRequest;
import org.kendar.llm.js.StandardScriptPolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * Runs {@code run_js} scripts in the chat's container (strategy {@code container}). The server is the only authority:
 * it owns the clocks, the heartbeats, the size caps and the kill; the runner in the container only proposes tool
 * calls, and every one of them goes through {@link ScriptPolicy#call} (this class decides nothing about a call). The
 * runner is untrusted: forged, out-of-order, unknown-tool or oversized messages are refused or end the run, and what it
 * returns is capped and sanitized. When Docker or the container is unavailable the run fails; it never runs anywhere
 * else. The wire contract is PROTOCOL.md.
 */
public final class ContainerScriptEngine implements ScriptEngine {

    public static final String STRATEGY = "container";

    private static final Logger LOG = LoggerFactory.getLogger(ContainerScriptEngine.class);
    private static final long POLL_MILLIS = 20;
    private static final int ERROR_CHARS = 4_000;

    private enum State { STARTING, RUNNING, WAITING_TOOL }

    private final JsSettings settings;
    private final Tuning tuning;
    private final RunnerLauncher launcher;
    private final Semaphore slots;
    private final ExecutorService calls = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "dockerjs-call");
        t.setDaemon(true);
        return t;
    });

    ContainerScriptEngine(JsSettings settings, Tuning tuning, RunnerLauncher launcher) {
        this.settings = settings;
        this.tuning = tuning;
        this.launcher = launcher;
        this.slots = settings.maxConcurrentRuns() > 0 ? new Semaphore(settings.maxConcurrentRuns(), true) : null;
    }

    @Override
    public String strategy() {
        return STRATEGY;
    }

    @Override
    public String describe() {
        return "container (docker exec " + DockerRunnerLauncher.RUN_COMMAND + ")";
    }

    @Override
    public JsResult run(ScriptRequest request) {
        if (slots != null) {
            try {
                if (!slots.tryAcquire(tuning.slotWaitMs(), TimeUnit.MILLISECONDS)) {
                    return failure("Too many scripts are running (at most " + settings.maxConcurrentRuns()
                            + " at once): try again shortly");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return failure("Interrupted while waiting for a free script slot");
            }
        }
        try {
            return new Run(request).execute();
        } finally {
            if (slots != null) slots.release();
        }
    }

    @Override
    public void close() {
        calls.shutdownNow();
    }

    static JsResult failure(String message) {
        return new JsResult(false, null, "", message, false, null);
    }

    /** A call handed to the policy and not answered yet. */
    private record Inflight(int n, String tool, String args, Future<String> result) {
    }

    /** One run; used by one thread. */
    private final class Run {
        final ScriptRequest req;
        final JsSettings limits;
        final String run = "r-" + Wire.random(12);
        final String token = Wire.random(32);
        final int timeoutSeconds;
        RunnerChannel channel;
        State state = State.STARTING;
        Inflight inflight;
        int lastAnswered;
        int replays;
        long heartbeatSeq;
        boolean cancelSent;
        long cancelDeadline;

        Run(ScriptRequest req) {
            this.req = req;
            this.limits = req.limitsOr(settings);
            this.timeoutSeconds = Math.max(1, Math.min(req.timeoutSeconds(), limits.maxTimeoutSeconds()));
        }

        JsResult execute() {
            if (Wire.bytes(req.code()) > tuning.codeBytes()) {
                return failure("The script is too large (limit " + tuning.codeBytes() / 1024 + " KB)");
            }
            String start;
            try {
                start = startMessage();
            } catch (JsonProcessingException e) {
                return failure("The script could not be prepared: " + e.getOriginalMessage());
            }
            if (Wire.bytes(start) > tuning.messageBytes()) return failure("The tool descriptions are too large to start a script");
            try {
                channel = launcher.open(req.chatId(), run, tuning.messageBytes());
            } catch (IOException | RuntimeException e) { // boundary: no container, no Docker: fail closed
                return unavailable(e.getMessage() == null ? e.toString() : e.getMessage());
            }
            try {
                return loop(start);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return forceKill("shutdown", "Cancelled: the calling thread was interrupted");
            } finally {
                if (inflight != null) inflight.result().cancel(true);
                channel.close();
            }
        }

        private JsResult unavailable(String why) {
            return failure("run_js is unavailable: the container script engine cannot run now (" + why
                    + "). run_js does not fall back to the in-process engine.");
        }

        private String startMessage() throws JsonProcessingException {
            ObjectNode m = Wire.message("start", run, token);
            m.put("chat", req.chatId());
            m.put("code", req.code());
            ObjectNode l = m.putObject("limits");
            l.put("timeoutMs", timeoutSeconds * 1000L);
            l.put("wallMs", limits.maxWallSeconds() * 1000L);
            l.put("statementLimit", limits.statementLimit());
            l.put("heapBytes", settings.maxHeapMemory());
            l.put("maxCalls", limits.maxInnerCalls());
            l.put("consoleBytes", tuning.consoleBytes());
            l.put("resultBytes", tuning.resultBytes());
            l.put("messageBytes", tuning.messageBytes());
            l.put("silenceMs", tuning.silenceMs());
            l.put("heartbeatMs", tuning.heartbeatMs());
            l.put("maxStackFrames", limits.maxStackFrames());
            l.put("maxAstDepth", settings.maxAstDepth());
            ArrayNode tools = m.putArray("tools");
            ScriptPolicy policy = req.policy();
            if (policy != null) {
                for (HarnessTool t : req.tools()) {
                    if (!policy.allowedTools().contains(t.name())) continue;
                    ObjectNode o = tools.addObject();
                    o.put("name", t.name());
                    o.put("description", String.valueOf(t.description()));
                    o.put("group", t.group());
                    o.put("kind", String.valueOf(t.kind()));
                    o.set("schema", t.inputSchema());
                }
            }
            return Wire.MAPPER.writeValueAsString(m);
        }

        private JsResult loop(String start) throws InterruptedException {
            long t0 = System.nanoTime();
            long lastTick = t0, lastHeartbeat = t0, lastRunnerMsg = t0;
            long scriptNanos = 0;
            long timeoutNs = timeoutSeconds * 1_000_000_000L;
            long wallNs = limits.maxWallSeconds() * 1_000_000_000L;
            BooleanSupplier cancelled = req.cancelled(), killNow = req.killNow();
            try {
                channel.send(start);
            } catch (IOException e) {
                return forceKill("shutdown", "The script runner could not be started: " + e.getMessage());
            }
            while (true) {
                long now = System.nanoTime();
                if (state == State.RUNNING) scriptNanos += now - lastTick;
                lastTick = now;
                if (killNow != null && killNow.getAsBoolean()) return forceKill("cancel_now", "Cancelled by the user");
                if (cancelled != null && !cancelSent && cancelled.getAsBoolean()) {
                    cancelSent = true;
                    long grace = limits.gracefulSeconds() * 1000L;
                    cancelDeadline = now + grace * 1_000_000L;
                    if (!trySend(kill("cancel", grace))) return forceKill("cancel", "Cancelled by the user");
                }
                if (cancelSent && now > cancelDeadline) return forceKill("cancel", "Cancelled by the user");
                if (scriptNanos > timeoutNs) {
                    return forceKill("timeout", "Timeout: the script ran longer than " + timeoutSeconds + " seconds");
                }
                if (now - t0 > wallNs) {
                    return forceKill("wall", "Timeout: the script ran longer than " + limits.maxWallSeconds()
                            + " seconds in total, tool calls included");
                }
                if (state == State.STARTING && (now - t0) / 1_000_000 > tuning.startMs()) {
                    return forceKill("timeout", "The script runner in the container did not start in time "
                            + "(is the sandbox image up to date?)");
                }
                if ((now - lastRunnerMsg) / 1_000_000 > tuning.silenceMs() * 2) {
                    return forceKill("shutdown", "The script runner stopped answering");
                }
                if ((now - lastHeartbeat) / 1_000_000 >= tuning.heartbeatMs()) {
                    lastHeartbeat = now;
                    ObjectNode hb = Wire.message("heartbeat", run, token);
                    hb.put("seq", ++heartbeatSeq);
                    hb.put("state", state.name().toLowerCase(java.util.Locale.ROOT));
                    if (!trySend(Wire.line(hb))) return forceKill("shutdown", "The script runner channel was lost");
                }
                if (inflight != null && inflight.result().isDone()) {
                    JsResult end = deliver();
                    if (end != null) return end;
                }
                RunnerChannel.Frame f = channel.read(POLL_MILLIS);
                switch (f.kind()) {
                    case NONE -> {
                    }
                    case EOF -> {
                        return forceKill("shutdown", cancelSent ? "Cancelled by the user"
                                : "The script runner exited without a result");
                    }
                    case OVERSIZED -> {
                        trySend(error("too_large", "message above " + tuning.messageBytes() + " bytes"));
                        return forceKill("forged", "The script runner sent a message that is too large");
                    }
                    case LINE -> {
                        lastRunnerMsg = System.nanoTime();
                        if (state == State.STARTING) state = State.RUNNING;
                        JsResult end = onMessage(f.line());
                        if (end != null) return end;
                    }
                }
            }
        }

        /** @return the end of the run, or null to go on */
        private JsResult onMessage(String line) {
            JsonNode m;
            try {
                m = Wire.MAPPER.readTree(line);
            } catch (JsonProcessingException e) {
                return violation("protocol", "The script runner sent a line that is not JSON");
            }
            if (m == null || !m.isObject()) return violation("protocol", "The script runner sent a message that is not an object");
            if (m.path("v").asInt(-1) != Tuning.VERSION) {
                trySend(error("unsupported_version", "server speaks " + Tuning.VERSION));
                return forceKill("shutdown", "The script runner in the container speaks protocol version "
                        + m.path("v") + ", this server speaks " + Tuning.VERSION + ": rebuild the sandbox image");
            }
            if (!Wire.sameSecret(Wire.text(m, "token"), token) || !run.equals(Wire.text(m, "run"))) {
                return forged("a message with a wrong run id or token");
            }
            String type = Wire.text(m, "type");
            if (type == null) return violation("protocol", "The script runner sent a message without a type");
            return switch (type) {
                case "heartbeat" -> null;
                case "call" -> onCall(m);
                case "done" -> onDone(m);
                case "error" -> onRunnerError(m);
                default -> violation("protocol", "The script runner sent an unknown message type");
            };
        }

        private JsResult onCall(JsonNode m) {
            JsonNode nNode = m.get("n");
            String tool = Wire.text(m, "tool");
            JsonNode args = m.get("args");
            if (nNode == null || !nNode.canConvertToInt() || tool == null || tool.isEmpty() || args == null
                    || !args.isObject()) {
                return forged("a call that is not well formed");
            }
            int n = nNode.asInt();
            String argsJson;
            try {
                argsJson = Wire.MAPPER.writeValueAsString(args);
            } catch (JsonProcessingException e) {
                return forged("a call with unreadable arguments");
            }
            if (inflight != null) {
                // the runner is sequential: only the redelivery of the call being answered is possible
                if (n != inflight.n() || !tool.equals(inflight.tool()) || !argsJson.equals(inflight.args())) {
                    return forged("a second call while call " + inflight.n() + " is pending");
                }
                return null;
            }
            if (Wire.bytes(argsJson) > tuning.argsBytes()) {
                // no answer: a script producing such arguments is misbehaving and a reply would desync call numbering
                return forceKill("forged", "The script runner sent a call with arguments above "
                        + tuning.argsBytes() / 1024 + " KB");
            }
            if (n <= lastAnswered && ++replays > tuning.maxReplays()) {
                return forged("too many redeliveries");
            }
            ScriptPolicy policy = req.policy();
            if (policy == null) {
                trySend(result(n, false, null, "This script has no tools", "refused", false));
                return null;
            }
            state = State.WAITING_TOOL;
            inflight = new Inflight(n, tool, argsJson, calls.submit(() -> policy.call(n, tool, argsJson)));
            return null;
        }

        /** The policy finished the pending call: answer the runner. @return the end of the run, or null */
        private JsResult deliver() {
            Inflight in = inflight;
            inflight = null;
            state = State.RUNNING;
            lastAnswered = Math.max(lastAnswered, in.n());
            try {
                String value = in.result().get();
                String capped = value == null ? "" : value;
                boolean truncated = false;
                int cap = tuning.resultValueBytes();
                String line;
                while (true) {
                    String v = Wire.cap(capped, cap);
                    truncated = truncated || v.length() != capped.length();
                    capped = v;
                    line = result(in.n(), true, capped, null, null, truncated);
                    if (Wire.bytes(line) <= tuning.messageBytes()) break;
                    cap = Math.max(1, Wire.bytes(capped) / 2); // JSON escapes grew it past the line cap
                }
                if (!trySend(line)) return forceKill("shutdown", "The script runner channel was lost");
                return null;
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                String message = cause.getMessage() == null || cause.getMessage().isBlank()
                        ? cause.getClass().getSimpleName() : cause.getMessage();
                String code = "failed";
                boolean kill = false;
                if (cause instanceof ScriptPolicyException pe) {
                    CallDecision d = pe.decision();
                    code = switch (d) {
                        case FORGED -> "sequence";
                        case NOT_ALLOWED, REFUSED -> "refused";
                        case BUDGET -> "budget";
                        default -> "failed";
                    };
                    kill = d == CallDecision.FORGED;
                }
                trySend(result(in.n(), false, null, Wire.cap(message, tuning.resultValueBytes() / 2), code, false));
                if (kill) return forceKill("forged", "The script runner sent a forged tool call and was stopped");
                return null;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return forceKill("shutdown", "Cancelled: the calling thread was interrupted");
            } catch (CancellationException e) {
                return forceKill("shutdown", "The tool call was cancelled");
            }
        }

        private JsResult onDone(JsonNode m) {
            boolean ok = m.path("ok").asBoolean(false);
            String console = Wire.sanitize(Wire.cap(Wire.text(m, "console"), tuning.consoleBytes()));
            if (console == null) console = "";
            String raw = Wire.text(m, "console");
            boolean truncated = m.path("consoleTruncated").asBoolean(false)
                    || raw != null && console.length() != Wire.sanitize(raw).length();
            if (inflight != null) inflight.result().cancel(true);
            awaitExit();
            if (!ok) {
                String error = cancelSent ? "Cancelled by the user"
                        : Wire.text(m, "error") != null ? Wire.text(m, "error")
                        : "The script failed (" + Wire.text(m, "code") + ")";
                return new JsResult(false, null, console, Wire.sanitize(Wire.cap(error, ERROR_CHARS)), truncated, null);
            }
            JsonNode v = m.get("value");
            String value = v == null || v.isNull() ? null : v.isTextual() ? v.asText() : v.toString();
            if (value != null && Wire.bytes(value) > tuning.resultBytes()) {
                return new JsResult(false, null, console, "The script's return value is too large (limit "
                        + tuning.resultBytes() / 1024 + " KB)", truncated, null);
            }
            return new JsResult(true, Wire.sanitize(value), console, null, truncated, null);
        }

        /**
         * After {@code done} the launcher waits for the runner to leave, removes the run directory and exits: the run is
         * over only then. Waits for the end of its output, at most {@link Tuning#exitMs()}; anything it still sends is
         * ignored (nothing is accepted after {@code done}).
         */
        private void awaitExit() {
            long end = System.nanoTime() + tuning.exitMs() * 1_000_000L;
            try {
                while (true) {
                    long left = (end - System.nanoTime()) / 1_000_000;
                    if (left <= 0) {
                        LOG.warn("The script runner of run {} did not exit within {} ms of its done", run, tuning.exitMs());
                        return;
                    }
                    RunnerChannel.Kind k = channel.read(Math.min(left, POLL_MILLIS)).kind();
                    if (k == RunnerChannel.Kind.EOF || k == RunnerChannel.Kind.OVERSIZED) return;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private JsResult onRunnerError(JsonNode m) {
            String code = Wire.text(m, "code");
            String message = Wire.sanitize(Wire.cap(Wire.text(m, "message"), 500));
            JsResult r = forceKill("shutdown", "unsupported_version".equals(code)
                    ? "The script runner in the container does not speak protocol version " + Tuning.VERSION
                    + ": rebuild the sandbox image"
                    : "The script runner reported an error (" + Wire.sanitize(code) + "): " + message);
            return r;
        }

        /** A message the protocol does not allow: tell the runner, end the run. */
        private JsResult violation(String code, String message) {
            trySend(error(code, message));
            return forceKill("forged", message);
        }

        private JsResult forged(String what) {
            StandardScriptPolicy.AUDIT.warn("ALERT run_js forged message run={} detail={}", run, what);
            return forceKill("forged", "The script runner sent " + what + " and was stopped");
        }

        /** Kills the runner whatever it answers: in-band message, then the daemon, then the container. */
        private JsResult forceKill(String reason, String message) {
            if (inflight != null) inflight.result().cancel(true);
            trySend(kill(reason, 0));
            boolean killed = false;
            try {
                killed = launcher.kill(req.chatId(), run, java.time.Duration.ofMillis(tuning.daemonKillMs()));
            } catch (RuntimeException e) { // boundary: the escalation below still runs
                LOG.warn("Killing run {} failed: {}", run, e.toString());
            }
            if (!killed) {
                LOG.warn("The container daemon did not kill run {}: restarting the container", run);
                try {
                    launcher.restartContainer(req.chatId(), run);
                } catch (RuntimeException e) { // boundary: nothing more can be done
                    LOG.warn("Restarting the container for run {} failed: {}", run, e.toString());
                }
            }
            return failure(message);
        }

        private boolean trySend(String line) {
            try {
                channel.send(line);
                return true;
            } catch (IOException e) {
                return false;
            }
        }

        private String kill(String reason, long graceMs) {
            ObjectNode k = Wire.message("kill", run, token);
            k.put("reason", reason);
            k.put("graceMs", graceMs);
            return Wire.line(k);
        }

        private String error(String code, String message) {
            ObjectNode e = Wire.message("error", run, token);
            e.put("code", code);
            e.put("message", message);
            return Wire.line(e);
        }

        private String result(int n, boolean ok, String value, String error, String code, boolean truncated) {
            ObjectNode r = Wire.message("result", run, token);
            r.put("n", n);
            r.put("ok", ok);
            if (ok) {
                r.put("value", value);
                if (truncated) r.put("truncated", true);
            } else {
                r.put("error", error);
                r.put("code", code);
            }
            return Wire.line(r);
        }
    }
}
