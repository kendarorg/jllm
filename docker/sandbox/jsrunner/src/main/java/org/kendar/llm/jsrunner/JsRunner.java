package org.kendar.llm.jsrunner;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.ResourceLimits;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.Value;
import org.graalvm.polyglot.proxy.ProxyExecutable;

import java.io.ByteArrayOutputStream;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The in-container script runner: GraalJS Community Edition compiled to a native image, one process per script run.
 * Speaks protocol version 1 (JSON Lines on stdin/stdout, see libs/plugins/jllm-dockerjs/PROTOCOL.md). It is started by the
 * {@code jsrun} launcher, which applies the OS limits; this class only proposes tool calls to the server.
 * <p>
 * Semantics mirror the in-process engine of jllm-js: the code is a function body, {@code tools.<name>(args)} is
 * synchronous, {@code print}, {@code load}, {@code loadWithNewGlobal} and {@code Graal} are not defined, and
 * {@code Java}, {@code Polyglot}, {@code require} and the Java package globals do not exist (host access is off).
 * Known difference: Community Edition has no heap/CPU/stack/AST sandbox options; the heap is capped by the launcher's
 * {@code -Xmx}, CPU by the launcher's rlimit and this class' clock, the call depth by the script thread's stack.
 */
public final class JsRunner {

    static final int VERSION = 1;
    private static final Pattern RUN_ID = Pattern.compile("[A-Za-z0-9_-]{8,64}");
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{43}");
    private static final Pattern TOOL_NAME = Pattern.compile("[A-Za-z0-9_.-]{1,128}");
    private static final int MAX_STACK_LINES = 20;
    private static final long SCRIPT_STACK_BYTES = 8L * 1024 * 1024;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    // limits (from start.limits, defaults from the protocol)
    private long timeoutMs = 30_000;
    private long wallMs = 300_000;
    private long statementLimit = 1_000_000;
    private int maxCalls = 200;
    private int consoleBytes = 50 * 1024;
    private int resultBytes = 1024 * 1024;
    private int messageBytes = 4 * 1024 * 1024;
    private long silenceMs = 30_000;
    private long heartbeatMs = 5_000;
    private long resendMs = 5_000;

    private String run;
    private String token;
    private final OutputStream stdout = new FileOutputStream(FileDescriptor.out);
    private final Object outLock = new Object();
    private final Object lock = new Object(); // guards the pending call
    private final ScriptClock clock = new ScriptClock();
    private final long startNanos = System.nanoTime();
    private volatile long lastRxNanos = System.nanoTime();
    private volatile Context ctx;
    private volatile String endMessage; // the reason the runner itself ended the script, null while none
    private volatile String endCode;
    private volatile long endedAtNanos;
    private volatile boolean stopping;
    private volatile boolean waitingTool;
    private int heartbeatSeq;
    private int calls;
    private int pendingN;
    private ObjectNode pendingCall;
    private long pendingSentNanos;
    private JsonNode pendingResult;
    private final Console console = new Console();

    private JsRunner() {
    }

    public static void main(String[] args) throws Exception {
        new JsRunner().start();
    }

    // ---------------------------------------------------------------------------------------------------------- start

    private void start() throws Exception {
        LineReader in = new LineReader(new FileInputStream(FileDescriptor.in), messageBytes);
        JsonNode start;
        try {
            byte[] first = in.next();
            if (first == null) halt(1);
            start = MAPPER.readTree(first);
        } catch (TooLong e) {
            sendError("too_large", "start message above " + messageBytes + " bytes", null);
            halt(2);
            return;
        } catch (JsonProcessingException e) {
            sendError("protocol", "start is not valid JSON", null);
            halt(2);
            return;
        }
        if (start == null || !start.isObject()) {
            sendError("protocol", "start is not an object", null);
            halt(2);
        }
        int v = start.path("v").asInt(-1);
        if (v != VERSION) {
            ObjectNode e = errorNode("unsupported_version", "runner speaks " + VERSION);
            e.putArray("supported").add(VERSION);
            sendRaw(e);
            halt(2);
        }
        if (!"start".equals(start.path("type").asText())) {
            sendError("protocol", "the first message must be start", null);
            halt(2);
        }
        run = start.path("run").asText("");
        token = start.path("token").asText("");
        if (!RUN_ID.matcher(run).matches() || !TOKEN.matcher(token).matches()) {
            sendError("protocol", "bad run id or token format", null);
            halt(2);
        }
        readLimits(start.path("limits"));
        in.setMax(messageBytes);
        List<Tool> tools = readTools(start.path("tools"));
        String code = start.path("code").asText(null);
        if (code == null) {
            sendError("protocol", "start has no code", run);
            halt(2);
        }
        console.max = consoleBytes;

        Thread reader = new Thread(() -> readLoop(in), "jsrunner-reader");
        reader.setDaemon(true);
        reader.start();
        Thread ticker = new Thread(this::tickLoop, "jsrunner-ticker");
        ticker.setDaemon(true);
        ticker.start();

        Thread script = new Thread(null, () -> runScript(code, tools), "jsrunner-script", SCRIPT_STACK_BYTES);
        script.start();
        script.join();
        halt(0);
    }

    private void readLimits(JsonNode l) {
        timeoutMs = clamp(l.path("timeoutMs").asLong(timeoutMs), 1, 3_600_000);
        wallMs = clamp(l.path("wallMs").asLong(wallMs), 1, 86_400_000);
        statementLimit = clamp(l.path("statementLimit").asLong(statementLimit), 1, Long.MAX_VALUE / 2);
        maxCalls = (int) clamp(l.path("maxCalls").asLong(maxCalls), 0, 100_000);
        consoleBytes = (int) clamp(l.path("consoleBytes").asLong(consoleBytes), 0, 16 * 1024 * 1024);
        resultBytes = (int) clamp(l.path("resultBytes").asLong(resultBytes), 1, 64 * 1024 * 1024);
        messageBytes = (int) clamp(l.path("messageBytes").asLong(messageBytes), 4096, 64 * 1024 * 1024);
        silenceMs = clamp(l.path("silenceMs").asLong(silenceMs), 1000, 3_600_000);
        heartbeatMs = clamp(l.path("heartbeatMs").asLong(heartbeatMs), 100, silenceMs / 3);
        resendMs = Math.max(heartbeatMs, clamp(l.path("resendMs").asLong(resendMs), 100, 3_600_000));
    }

    private static long clamp(long v, long lo, long hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private record Tool(String name, String description, String group, String kind) {
        String jsName() {
            return name.replace('-', '_');
        }
    }

    private List<Tool> readTools(JsonNode arr) {
        List<Tool> tools = new ArrayList<>();
        Map<String, String> seen = new LinkedHashMap<>();
        if (arr.isArray()) {
            for (JsonNode t : arr) {
                String name = t.path("name").asText("");
                if (!TOOL_NAME.matcher(name).matches()) {
                    sendError("protocol", "bad tool name", run);
                    halt(2);
                }
                Tool tool = new Tool(name, t.path("description").asText(""), t.path("group").asText(""),
                        t.path("kind").asText(""));
                String prev = seen.putIfAbsent(tool.jsName(), name);
                if (prev != null && !prev.equals(name)) {
                    sendError("protocol", "tools '" + prev + "' and '" + name + "' have the same JavaScript name", run);
                    halt(2);
                }
                tools.add(tool);
            }
        }
        tools.sort(Comparator.comparing(Tool::name));
        return tools;
    }

    // ---------------------------------------------------------------------------------------------------- the script

    private void runScript(String code, List<Tool> tools) {
        long cpuStart = cpuNanos();
        try {
            ResourceLimits limits = ResourceLimits.newBuilder().statementLimit(statementLimit, null).build();
            Context c = Context.newBuilder("js")
                    .resourceLimits(limits)
                    .out(console)
                    .err(console)
                    .option("engine.WarnInterpreterOnly", "false")
                    .option("js.print", "false")
                    .option("js.load", "false")
                    .option("js.graal-builtin", "false")
                    .build();
            ctx = c;
            if (stopping) { // a kill arrived while the context was being built
                finishFailure(endCode == null ? "cancelled" : endCode, endMessage == null ? "Cancelled" : endMessage,
                        cpuStart);
                return;
            }
            clock.resume();
            c.getBindings("js").putMember("__invoke", (ProxyExecutable) a -> invoke(a[0].asString(), a[1].asString()));
            c.eval(Source.create("js", library(tools)));
            Value v = c.eval("js", "JSON.stringify((function(){\n" + code + "\n})())");
            clock.pause();
            String json = v.isString() ? v.asString() : null;
            finishSuccess(json, cpuStart);
        } catch (PolyglotException e) {
            clock.pause();
            failureOf(e, cpuStart);
        } catch (OutOfMemoryError e) {
            console.clearHeavy();
            finishFailure("memory", "Memory limit: the script used more than the heap allowed", cpuStart);
        } catch (RuntimeException e) { // boundary: a context closed under the script
            finishFailure(endCode != null ? endCode : "internal",
                    endMessage != null ? endMessage : "Internal error: " + message(e), cpuStart);
        } catch (Throwable t) { // boundary: an Error (missing class, native image limitation) must still end the run with done
            t.printStackTrace();
            finishFailure("internal", "Internal error: " + t, cpuStart);
        }
    }

    private void failureOf(PolyglotException e, long cpuStart) {
        if (endMessage != null) {
            finishFailure(endCode, endMessage, cpuStart);
            return;
        }
        String m = String.valueOf(e.getMessage());
        String l = m.toLowerCase(java.util.Locale.ROOT);
        if (e.isResourceExhausted()) {
            if (l.contains("statement")) {
                finishFailure("statements", "Limit reached: the script executed more than " + statementLimit
                        + " statements", cpuStart);
            } else if (l.contains("memory") || l.contains("heap")) {
                finishFailure("memory", "Limit reached: the script used too much memory", cpuStart);
            } else if (l.contains("stack") || l.contains("frame")) {
                finishFailure("stack", "Limit reached: the script call stack is too deep", cpuStart);
            } else {
                finishFailure("internal", "Limit reached: " + m.split("\n")[0], cpuStart);
            }
        } else if (e.isCancelled()) {
            finishFailure("cancelled", "Cancelled", cpuStart);
        } else if (e.isInternalError()) {
            finishFailure("internal", "Internal error: " + m.split("\n")[0], cpuStart);
        } else {
            finishFailure("script", describe(e), cpuStart);
        }
    }

    /** Same shape as the in-process engine: message, line number of the script (the wrapper adds one line). */
    private static String describe(PolyglotException e) {
        String msg = String.valueOf(e.getMessage());
        int line = e.getSourceLocation() != null ? e.getSourceLocation().getStartLine() : -1;
        for (var f : e.getPolyglotStackTrace()) {
            if (line > 1) break;
            if (f.isGuestFrame() && f.getSourceLocation() != null) line = f.getSourceLocation().getStartLine();
        }
        if (line > 1) msg += " at line " + (line - 1);
        String[] lines = msg.split("\n");
        if (lines.length > MAX_STACK_LINES) msg = String.join("\n", Arrays.copyOf(lines, MAX_STACK_LINES));
        return msg;
    }

    private static String message(Throwable t) {
        String m = t.getMessage();
        return m == null || m.isBlank() ? t.getClass().getSimpleName() : m.split("\n")[0];
    }

    /** The bridge as JS sees it: a JSON envelope, {value} or {error}; the library rethrows errors as Error. */
    private String invoke(String name, String argsJson) {
        ObjectNode env = MAPPER.createObjectNode();
        if (stopping) {
            env.put("error", endMessage == null ? "Cancelled" : endMessage);
            return env.toString();
        }
        int n;
        synchronized (lock) {
            n = ++calls;
        }
        if (n > maxCalls) {
            env.put("error", "Too many tool calls in one script (limit " + maxCalls + "): return what you have");
            return env.toString();
        }
        JsonNode args;
        try {
            args = MAPPER.readTree(argsJson);
        } catch (JsonProcessingException e) {
            args = null;
        }
        if (args == null || !args.isObject()) {
            env.put("error", "The arguments of a tool must be an object");
            return env.toString();
        }
        ObjectNode call = base("call");
        call.put("n", n);
        call.put("tool", name);
        call.set("args", args);
        if (serializedSize(call) > messageBytes) {
            env.put("error", "The arguments are too large (limit " + messageBytes + " bytes)");
            return env.toString();
        }
        clock.pause(); // the tool may wait for the user or the network: that time is not the script's
        JsonNode result = null;
        try {
            synchronized (lock) {
                pendingN = n;
                pendingCall = call;
                pendingResult = null;
                pendingSentNanos = System.nanoTime();
                waitingTool = true;
            }
            sendRaw(call);
            synchronized (lock) {
                while (pendingResult == null && !stopping) {
                    try {
                        lock.wait(200);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        stopping = true;
                    }
                }
                result = pendingResult;
                pendingN = 0;
                pendingCall = null;
                waitingTool = false;
            }
        } finally {
            if (!stopping) clock.resume();
        }
        if (result == null) {
            env.put("error", endMessage == null ? "Cancelled" : endMessage);
        } else if (result.path("ok").asBoolean(false)) {
            env.put("value", result.path("value").asText(""));
        } else {
            env.put("error", result.path("error").asText("The tool failed"));
        }
        return env.toString();
    }

    /** Deterministic, same text as the in-process ToolLibrary. */
    static String library(List<Tool> sorted) {
        StringBuilder sb = new StringBuilder();
        sb.append("(function () {\n");
        sb.append("  const call = globalThis.__invoke;\n");
        sb.append("  delete globalThis.__invoke;\n");
        sb.append("  const run = (name, args) => {\n");
        sb.append("    const r = JSON.parse(call(name, JSON.stringify(args === undefined || args === null ? {} : args)));\n");
        sb.append("    if (r.error !== undefined) throw new Error(r.error);\n");
        sb.append("    try { return JSON.parse(r.value); } catch (e) { return r.value; }\n");
        sb.append("  };\n");
        sb.append("  const tools = {\n");
        for (Tool t : sorted) {
            sb.append("    /**\n");
            for (String line : t.description().split("\\R")) {
                sb.append("     * ").append(line.replace("*/", "* /")).append('\n');
            }
            sb.append("     * @group ").append(oneLine(t.group())).append("\n");
            sb.append("     * @kind ").append(oneLine(t.kind())).append("\n");
            sb.append("     */\n");
            sb.append("    ").append(quote(t.jsName())).append(": (args) => run(").append(quote(t.name()))
                    .append(", args),\n");
        }
        sb.append("  };\n");
        sb.append("  Object.defineProperty(globalThis, 'tools', "
                + "{ value: Object.freeze(tools), writable: false, configurable: false, enumerable: true });\n");
        sb.append("})();\n");
        return sb.toString();
    }

    private static String oneLine(String s) {
        return s.replaceAll("\\R", " ").replace("*/", "* /");
    }

    private static String quote(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            if (c == '"' || c == '\\') sb.append('\\');
            sb.append(c);
        }
        return sb.append('"').toString();
    }

    // ------------------------------------------------------------------------------------------------- done messages

    private void finishSuccess(String json, long cpuStart) {
        if (endMessage != null) { // the runner ended the script itself, but it returned anyway: the end wins
            finishFailure(endCode, endMessage, cpuStart);
            return;
        }
        if (json != null && json.getBytes(StandardCharsets.UTF_8).length > resultBytes) {
            finishFailure("result_too_large", "Result too large: the returned value exceeds " + resultBytes
                    + " bytes", cpuStart);
            return;
        }
        ObjectNode d = doneBase(true, cpuStart);
        if (json != null) d.put("value", json);
        sendDone(d, cpuStart);
    }

    private void finishFailure(String code, String error, long cpuStart) {
        ObjectNode d = doneBase(false, cpuStart);
        d.put("error", error);
        d.put("code", code);
        sendDone(d, cpuStart);
    }

    private ObjectNode doneBase(boolean ok, long cpuStart) {
        ObjectNode d = base("done");
        d.put("ok", ok);
        d.put("console", console.text());
        d.put("consoleTruncated", console.truncated());
        d.put("calls", Math.min(calls, maxCalls));
        d.put("cpuMs", Math.max(0, (cpuNanos() - cpuStart) / 1_000_000));
        d.put("wallMs", (System.nanoTime() - startNanos) / 1_000_000);
        return d;
    }

    private void sendDone(ObjectNode d, long cpuStart) {
        if (serializedSize(d) > messageBytes) { // escaping can grow a value above the line cap
            d.remove("value");
            d.put("ok", false);
            d.put("code", "result_too_large");
            d.put("error", "Result too large: the message exceeds " + messageBytes + " bytes");
            d.put("console", "");
            d.put("consoleTruncated", true);
        }
        sendRaw(d);
    }

    // ------------------------------------------------------------------------------------- input and clocks (threads)

    private void readLoop(LineReader in) {
        while (true) {
            byte[] line;
            try {
                line = in.next();
            } catch (TooLong e) {
                sendError("too_large", "message above " + messageBytes + " bytes", run);
                halt(2);
                return;
            } catch (IOException e) {
                line = null;
            }
            if (line == null) { // stdin closed: an implicit kill, reason shutdown
                kill("shutdown", 0);
                return;
            }
            lastRxNanos = System.nanoTime();
            JsonNode m;
            try {
                m = MAPPER.readTree(line);
            } catch (IOException e) {
                sendError("protocol", "malformed message", run);
                halt(2);
                return;
            }
            if (m == null || !m.isObject()) continue; // blank
            if (m.path("v").asInt(-1) != VERSION) {
                sendError("unsupported_version", "runner speaks " + VERSION, run);
                halt(2);
            }
            if (!run.equals(m.path("run").asText()) || !MessageDigest.isEqual(
                    token.getBytes(StandardCharsets.UTF_8), m.path("token").asText("").getBytes(StandardCharsets.UTF_8))) {
                sendError("bad_token", "run or token mismatch", run);
                halt(2);
            }
            switch (m.path("type").asText()) {
                case "heartbeat" -> { /* only resets the silence timer */ }
                case "result" -> deliver(m);
                case "kill" -> kill(m.path("reason").asText("cancel"), m.path("graceMs").asLong(0));
                default -> {
                    sendError("protocol", "unexpected message type", run);
                    halt(2);
                }
            }
        }
    }

    private void deliver(JsonNode m) {
        synchronized (lock) {
            // ignore a result for another call, and a duplicate of one already delivered
            if (pendingN != 0 && pendingResult == null && m.path("n").asInt(-1) == pendingN) {
                pendingResult = m;
                lock.notifyAll();
            }
        }
    }

    private void kill(String reason, long graceMs) {
        String msg = switch (reason) {
            case "timeout" -> "Timeout: the script ran longer than " + secs(timeoutMs) + " seconds";
            case "wall" -> wallMessage();
            case "memory" -> "Memory limit: the script used too much memory";
            case "shutdown" -> "Cancelled: the server closed the channel";
            default -> "Cancelled by the user";
        };
        String code = switch (reason) {
            case "timeout" -> "timeout";
            case "wall" -> "wall";
            case "memory" -> "memory";
            default -> "cancelled";
        };
        if (graceMs <= 0 || "shutdown".equals(reason)) halt(0);
        stop(code, msg);
        // the ticker halts the process once the grace period is over
        graceDeadlineNanos = System.nanoTime() + graceMs * 1_000_000L;
    }

    private volatile long graceDeadlineNanos;

    /** Ends the script from outside: cooperative, the script thread sends the done message. */
    private void stop(String code, String message) {
        synchronized (lock) {
            if (stopping) return;
            endCode = code;
            endMessage = message;
            stopping = true;
            endedAtNanos = System.nanoTime();
            lock.notifyAll();
        }
        Context c = ctx;
        if (c != null) {
            try {
                c.close(true);
            } catch (RuntimeException e) { // boundary: closing is best effort, the hard deadline follows
                System.err.println("close failed: " + e);
            }
        }
    }

    private void tickLoop() {
        long nextBeat = System.nanoTime();
        long hardMs = 3000; // after a cancel, the script thread gets this long before the runner reports and exits
        while (true) {
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            long now = System.nanoTime();
            if ((now - lastRxNanos) / 1_000_000 > silenceMs) {
                sendError("silence", "no message from the server for " + silenceMs + " ms", run);
                halt(3);
            }
            if (now >= nextBeat) {
                nextBeat = now + heartbeatMs * 1_000_000L;
                ObjectNode h = base("heartbeat");
                h.put("seq", ++heartbeatSeq);
                h.put("state", waitingTool ? "waiting_tool" : "running");
                sendRaw(h);
            }
            ObjectNode resend = null;
            synchronized (lock) {
                if (pendingCall != null && pendingResult == null && (now - pendingSentNanos) / 1_000_000 >= resendMs) {
                    pendingSentNanos = now;
                    resend = pendingCall;
                }
            }
            if (resend != null) sendRaw(resend);
            if (!stopping) {
                if (clock.elapsedMs() > timeoutMs) {
                    stop("timeout", "Timeout: the script ran longer than " + secs(timeoutMs) + " seconds");
                } else if ((now - startNanos) / 1_000_000 > wallMs) {
                    stop("wall", wallMessage());
                }
            } else {
                long limit = graceDeadlineNanos != 0 ? graceDeadlineNanos : endedAtNanos + hardMs * 1_000_000L;
                if (now > limit) { // the script thread did not leave: report and exit
                    ObjectNode d = doneBase(false, cpuNanos());
                    d.put("error", endMessage == null ? "Cancelled" : endMessage);
                    d.put("code", endCode == null ? "cancelled" : endCode);
                    sendRaw(d);
                    halt(0);
                }
            }
        }
    }

    private static long secs(long ms) {
        return Math.max(1, (ms + 999) / 1000);
    }

    private String wallMessage() {
        return "Timeout: the script ran longer than " + secs(wallMs) + " seconds in total, tool calls included";
    }

    // ------------------------------------------------------------------------------------------------------- output

    private ObjectNode base(String type) {
        ObjectNode n = MAPPER.createObjectNode();
        n.put("v", VERSION);
        n.put("type", type);
        if (run != null) n.put("run", run);
        if (token != null) n.put("token", token);
        return n;
    }

    private ObjectNode errorNode(String code, String message) {
        ObjectNode n = base("error");
        n.put("code", code);
        n.put("message", message);
        return n;
    }

    private void sendError(String code, String message, String runId) {
        sendRaw(errorNode(code, message));
    }

    private static int serializedSize(JsonNode n) {
        return n.toString().getBytes(StandardCharsets.UTF_8).length;
    }

    /** One JSON line, written atomically with respect to the other threads. */
    private void sendRaw(JsonNode n) {
        byte[] line = (n.toString() + "\n").getBytes(StandardCharsets.UTF_8);
        synchronized (outLock) {
            try {
                stdout.write(line);
                stdout.flush();
            } catch (IOException e) { // the server is gone: nothing to tell it
                halt(4);
            }
        }
    }

    private static void halt(int code) {
        Runtime.getRuntime().halt(code);
    }

    /** CPU time of the whole process (the script, the collector, the engine threads); informational only. */
    private static long cpuNanos() {
        try {
            return ProcessHandle.current().info().totalCpuDuration().map(java.time.Duration::toNanos).orElse(0L);
        } catch (RuntimeException e) { // not available on every platform
            return 0;
        }
    }

    // ---------------------------------------------------------------------------------------------------- helpers

    /** Script time: runs while the script executes, paused while a tool call is pending. */
    static final class ScriptClock {
        private long accumulatedNanos;
        private long since; // 0 while paused

        synchronized void resume() {
            if (since == 0) since = System.nanoTime();
        }

        synchronized void pause() {
            if (since != 0) {
                accumulatedNanos += System.nanoTime() - since;
                since = 0;
            }
        }

        synchronized long elapsedMs() {
            long total = accumulatedNanos + (since == 0 ? 0 : System.nanoTime() - since);
            return total / 1_000_000;
        }
    }

    /** Console buffer that stops growing at the cap. */
    static final class Console extends ByteArrayOutputStream {
        volatile int max = 50 * 1024;
        private boolean truncated;

        @Override
        public synchronized void write(int b) {
            if (count >= max) truncated = true;
            else super.write(b);
        }

        @Override
        public synchronized void write(byte[] b, int off, int len) {
            int room = max - count;
            if (len > room) truncated = true;
            if (room > 0) super.write(b, off, Math.min(len, room));
        }

        synchronized String text() {
            return new String(buf, 0, count, StandardCharsets.UTF_8);
        }

        synchronized boolean truncated() {
            return truncated;
        }

        synchronized void clearHeavy() { // free memory before reporting an out-of-memory end
            if (count > 4096) count = 4096;
        }
    }

    static final class TooLong extends IOException {
        TooLong() {
            super("line too long");
        }
    }

    /** Reads lines of at most {@code max} bytes; never buffers more than {@code max + 1}. Blank lines are skipped. */
    static final class LineReader {
        private final InputStream in;
        private volatile int max;
        private final byte[] chunk = new byte[8192];
        private int pos;
        private int len;

        LineReader(InputStream in, int max) {
            this.in = in;
            this.max = max;
        }

        void setMax(int max) {
            this.max = max;
        }

        /** The next non-blank line without its terminator, null at end of stream. */
        byte[] next() throws IOException {
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            while (true) {
                if (pos == len) {
                    len = in.read(chunk, 0, chunk.length);
                    pos = 0;
                    if (len < 0) {
                        len = 0;
                        if (line.size() == 0) return null;
                        return line.toByteArray(); // last line without terminator
                    }
                }
                while (pos < len) {
                    byte b = chunk[pos++];
                    if (b == '\n') {
                        if (line.size() == 0 || isBlank(line.toByteArray())) {
                            line.reset();
                            continue;
                        }
                        return line.toByteArray();
                    }
                    if (line.size() >= max) throw new TooLong();
                    line.write(b);
                }
            }
        }

        private static boolean isBlank(byte[] b) {
            for (byte x : b) if (x != ' ' && x != '\t' && x != '\r') return false;
            return true;
        }
    }
}
