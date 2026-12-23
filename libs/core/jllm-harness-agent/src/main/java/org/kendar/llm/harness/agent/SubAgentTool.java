package org.kendar.llm.harness.agent;

import org.kendar.llm.harness.error.ToolInputException;
import org.kendar.llm.harness.auth.CallerScope;
import org.kendar.llm.harness.auth.RunLimits;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.error.HarnessFailure;
import org.kendar.llm.harness.permission.PermissionMode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.kendar.llm.harness.tools.HarnessTool;
import org.kendar.llm.harness.tools.ToolContext;
import org.kendar.llm.harness.tools.ToolKind;
import org.kendar.llm.harness.util.Uuids;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Supplier;

/**
 * Fan-out: runs several independent tasks in parallel, each in its own sub-agent loop. A sub-agent runs in the mode
 * of its caller (a read-only type always as PLAN with read-only tools); approvals it needs go to the user.
 * Deliberately NOT a HarnessToolSet (the registry would then depend on the loop that depends on the registry);
 * the agent loop adds it to the main agent's tool list only. Sub-agents never see this tool.
 */
public class SubAgentTool implements HarnessTool {

    private static final Logger log = LoggerFactory.getLogger(SubAgentTool.class);
    private static final int MAX_PROMPTS = 8;

    private final Supplier<SubAgentRunner> loop;
    private final ObjectMapper mapper;
    private final AgentCatalog agents;
    private final boolean parallel;
    private final java.util.function.Function<String, RunLimits> limitsOf;
    /** Serial writer sub-agents: one at a time per working directory (chats with their own directory do not wait). */
    private static final java.util.concurrent.ConcurrentHashMap<Object, java.util.concurrent.locks.ReentrantLock>
            WORK_DIR_LOCKS = new java.util.concurrent.ConcurrentHashMap<>();
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    /**
     * @param parallel     false runs the prompts one after the other, in order
     * @param limitsOf     chat id to the limits of its run, read at each {@code task} call: the sub-agent timeout (longest
     *                     a sub-agent may run, from the moment it starts; time waiting for the directory lock does
     *                     not count; it is cancelled and reported as {@code timeout}) and the batch timeout (longest
     *                     the whole call may take; sub-agents still running are cancelled and reported as
     *                     {@code timeout})
     */
    public SubAgentTool(Supplier<SubAgentRunner> loop, ObjectMapper mapper, AgentCatalog agents, boolean parallel,
                        java.util.function.Function<String, RunLimits> limitsOf) {
        if (limitsOf == null) throw new IllegalArgumentException("limitsOf is required");
        this.loop = loop;
        this.mapper = mapper;
        this.agents = agents;
        this.parallel = parallel;
        this.limitsOf = limitsOf;
    }

    @Override public String name() { return "task"; }

    @Override
    public String description() {
        return "Run several independent investigations or self-contained tasks, each by its own sub-agent with "
                + "its own context. Use for broad fan-out (e.g. one prompt per repository or per question). Also when the "
                + "user asks to delegate, even for one prompt. Each "
                + "prompt must be self-contained. Returns one result per prompt; some may have failed. Agent types: "
                + agents.all().stream().map(a -> a.name() + " (" + a.description() + ")")
                        .collect(java.util.stream.Collectors.joining("; ")) + ".";
    }

    @Override
    public JsonNode inputSchema() {
        ObjectNode root = mapper.createObjectNode();
        root.put("type", "object");
        ObjectNode props = root.putObject("properties");
        ObjectNode type = props.putObject("subagent_type");
        type.put("type", "string");
        type.put("description", "Agent type for every prompt; default " + AgentCatalog.DEFAULT);
        ArrayNode names = type.putArray("enum");
        agents.all().forEach(a -> names.add(a.name()));
        ObjectNode prompts = props.putObject("prompts");
        prompts.put("type", "array");
        prompts.put("description", "Self-contained investigation prompts (max " + MAX_PROMPTS + ")");
        prompts.putObject("items").put("type", "string");
        root.putArray("required").add("prompts");
        return root;
    }

    @Override public String group() { return "Agents"; }

    @Override public ToolKind kind() { return ToolKind.READ_ONLY; }

    @Override
    public String execute(ToolContext ctx, JsonNode input) throws Exception {
        List<String> prompts = new ArrayList<>();
        for (JsonNode p : input.path("prompts")) {
            if (p.isTextual() && !p.asText().isBlank()) prompts.add(p.asText());
        }
        if (prompts.isEmpty()) throw new ToolInputException("'prompts' must be a non-empty array of strings");
        if (prompts.size() > MAX_PROMPTS) prompts = prompts.subList(0, MAX_PROMPTS);

        String typeName = input.path("subagent_type").asText(AgentCatalog.DEFAULT);
        AgentDefinition type = agents.get(typeName);
        if (type == null) throw new ToolInputException("Unknown agent type '" + typeName + "'");

        SubAgentRunner runner = loop.get();
        PermissionMode mode = ctx.mode();
        // writers that land in the working directory would race on the same files: run them one after the other
        boolean serial = !parallel
                || (!type.readOnly() && (mode == PermissionMode.EDIT || mode == PermissionMode.AUTO));
        ExecutorService batchExecutor = !serial ? executor
                : Executors.newSingleThreadExecutor(Thread.ofVirtual().factory());
        java.util.concurrent.locks.ReentrantLock dirLock = serial ? WORK_DIR_LOCKS.computeIfAbsent(lockKey(ctx),
                k -> new java.util.concurrent.locks.ReentrantLock(true)) : null;
        java.util.function.BooleanSupplier cancelled = ctx.run() == null ? () -> false : ctx.run().cancelled();
        List<Future<String>> futures = new ArrayList<>();
        List<java.util.concurrent.atomic.AtomicLong> started = new ArrayList<>();
        List<String> runIds = new ArrayList<>();
        for (String prompt : prompts) {
            String runId = Uuids.v7String();
            runIds.add(runId);
            java.util.concurrent.atomic.AtomicLong startedAt = new java.util.concurrent.atomic.AtomicLong();
            started.add(startedAt);
            futures.add(batchExecutor.submit(CallerScope.wrapCallable(() -> {
                // serial: a sub-agent runs to its end before any other in the same directory starts, even across
                // `task` calls and chats; waiting stops on cancel or interrupt
                if (dirLock != null) {
                    while (!dirLock.tryLock(200, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                        if (cancelled.getAsBoolean()) {
                            throw new SubAgentIncompleteException("cancelled", "",
                                    "Cancelled while waiting for another sub-agent writing in the same directory");
                        }
                    }
                }
                try {
                    startedAt.set(System.nanoTime());
                    return runner.run(new SubAgentRequest(ctx.chatId(), ctx.toolUseId(), prompt, type, mode, ctx.run(), runId));
                } finally {
                    if (dirLock != null) dirLock.unlock();
                }
            })));
        }
        ArrayNode results = mapper.createArrayNode();
        RunLimits limits = limitsOf.apply(ctx.chatId());
        java.time.Duration agentTimeout = limits.subAgentTimeout();
        java.time.Duration batchTimeout = limits.subAgentBatchTimeout();
        long batchDeadline = System.nanoTime() + batchTimeout.toNanos();
        try {
            for (int i = 0; i < futures.size(); i++) {
                ObjectNode r = results.addObject();
                r.put("prompt", prompts.get(i));
                r.put("runId", runIds.get(i));
                try {
                    String answer = await(futures.get(i), started.get(i), batchDeadline, agentTimeout, batchTimeout);
                    r.put("status", "ok");
                    r.put("result", answer);
                } catch (InterruptedException e) {
                    // the caller was cancelled: stop the others too
                    Thread.currentThread().interrupt();
                    futures.forEach(f -> f.cancel(true));
                    r.put("status", "cancelled");
                    r.put("result", "");
                } catch (java.util.concurrent.TimeoutException e) {
                    futures.get(i).cancel(true);
                    r.put("status", "timeout");
                    r.put("result", "");
                    r.put("warning", e.getMessage());
                } catch (java.util.concurrent.CancellationException e) {
                    r.put("status", "cancelled");
                    r.put("result", "");
                } catch (Exception e) { // boundary: sub-agent boundary: an incomplete run is reported, any other failure rethrown
                    Throwable cause = e.getCause() != null ? e.getCause() : e;
                    if (cause instanceof SubAgentIncompleteException inc) {
                        // ended without a final answer: what it produced, and why it is incomplete
                        r.put("status", inc.status());
                        r.put("result", inc.partial());
                        r.put("warning", inc.getMessage());
                    } else {
                        r.put("status", "failed");
                        if (!(cause instanceof HarnessFailure)) log.warn("Sub-agent {} failed unexpectedly", runIds.get(i), cause);
                        r.put("result", HarnessFailure.publicMessage(cause));
                    }
                }
            }
        } finally {
            if (batchExecutor != executor) batchExecutor.shutdownNow();
        }
        return mapper.writeValueAsString(results);
    }

    /**
     * Waits for one sub-agent: until it ends, its own timeout (counted from its start) or the batch deadline.
     *
     * @throws java.util.concurrent.TimeoutException when either limit passes first
     */
    private String await(Future<String> f, java.util.concurrent.atomic.AtomicLong startedAt, long batchDeadline,
                         java.time.Duration agentTimeout, java.time.Duration batchTimeout) throws Exception {
        while (true) {
            if (f.isDone()) return f.get(); // finished results are kept even when the deadline has passed
            long now = System.nanoTime();
            long begun = startedAt.get();
            if (now - batchDeadline >= 0) {
                throw new java.util.concurrent.TimeoutException("Sub-agent batch timeout of " + fmt(batchTimeout)
                        + " reached");
            }
            long limit = batchDeadline;
            if (begun != 0) {
                long own = begun + agentTimeout.toNanos();
                if (now - own >= 0) {
                    throw new java.util.concurrent.TimeoutException("Sub-agent timeout of " + fmt(agentTimeout)
                            + " reached");
                }
                if (own - limit < 0) limit = own;
            }
            long waitNanos = Math.min(limit - now, java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(100));
            try {
                return f.get(Math.max(1, waitNanos), java.util.concurrent.TimeUnit.NANOSECONDS);
            } catch (java.util.concurrent.TimeoutException e) {
                // poll again: the start time and the deadlines are re-read
            }
        }
    }

    private static String fmt(java.time.Duration d) {
        long ms = d.toMillis();
        return ms < 1000 || ms % 1000 != 0 ? ms + "ms" : (ms / 1000) + "s";
    }

    /** The working directory the sub-agents write into: the key of the serial lock. */
    private static Object lockKey(ToolContext ctx) {
        if (ctx.workDir() != null) return ctx.workDir().toAbsolutePath().normalize();
        return "chat:" + ctx.chatId(); // files in a container of the chat
    }
}
