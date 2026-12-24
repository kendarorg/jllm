package org.kendar.llm.harness.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.Prompts;
import org.kendar.llm.harness.auth.UserPolicy;
import org.kendar.llm.harness.hooks.HookContext;
import org.kendar.llm.harness.hooks.HookEvent;
import org.kendar.llm.harness.hooks.HookResult;
import org.kendar.llm.harness.llm.ModelClient;
import org.kendar.llm.harness.llm.TemperatureModelClient;
import org.kendar.llm.harness.llm.ThinkingModelClient;
import org.kendar.llm.harness.llm.Usage;
import org.kendar.llm.harness.permission.PermissionMode;
import org.kendar.llm.harness.run.RunRequest;
import org.kendar.llm.harness.run.RunResult;
import org.kendar.llm.harness.run.RunStatus;
import org.kendar.llm.harness.safety.ContentWarnings;
import org.kendar.llm.harness.session.ChatSessionData;
import org.kendar.llm.harness.session.SubAgentRunData;
import org.kendar.llm.harness.tools.HarnessTool;
import org.kendar.llm.harness.tools.ToolContext;
import org.kendar.llm.harness.tools.ToolKind;
import org.kendar.llm.harness.util.Uuids;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * Runs sub-agents (the fan-out tool) and agent tasks (flow steps) in their own message log. The transcript stays out of
 * the chat log and goes to the run audit trail; the token usage is billed to the chat.
 */
public class SubAgentRunner {
    private static final Logger log = LoggerFactory.getLogger(SubAgentRunner.class);

    private final AgentLoop.Deps deps;
    private final ToolOffer offer;
    private final TaintTracker taint;
    private final ModeNote modeNote;
    private final Function<LoopRequest, AgentLoop.LoopResult> loop;
    private final AtomicInteger seq = new AtomicInteger();
    private final Map<String, ActiveSubAgent> active = new ConcurrentHashMap<>();
    /** Steering messages waiting for each running sub-agent, by label; applied at its next turn boundary. */
    private final Map<String, java.util.concurrent.ConcurrentLinkedQueue<String>> steering = new ConcurrentHashMap<>();
    /** Where the events of each running sub-agent go (its parent's sink), by label. */
    private final Map<String, EventSink> parentSinks = new ConcurrentHashMap<>();

    /** Told the chat whose running sub-agents changed (one started or ended). */
    private volatile java.util.function.Consumer<String> activeChanged = chatId -> { };

    /** Sets what runs when a sub-agent of a chat starts or ends (the copy other nodes of a cluster read). */
    public void onActiveChange(java.util.function.Consumer<String> listener) {
        this.activeChanged = listener == null ? chatId -> { } : listener;
    }

    private void activeChanged(String chatId) {
        try {
            activeChanged.accept(chatId);
        } catch (RuntimeException e) { // boundary: the copy for other nodes never stops a sub-agent
            log.warn("Active sub-agents of chat {} not published: {}", chatId, e.toString());
        }
    }

    SubAgentRunner(AgentLoop.Deps deps, ToolOffer offer, TaintTracker taint, ModeNote modeNote,
                   Function<LoopRequest, AgentLoop.LoopResult> loop) {
        this.deps = deps;
        this.offer = offer;
        this.taint = taint;
        this.modeNote = modeNote;
        this.loop = loop;
    }

    /** The sub-agents running for the chat, oldest first. */
    public List<ActiveSubAgent> activeSubAgents(String chatId) {
        return active.values().stream().filter(a -> a.chatId().equals(chatId))
                .sorted(Comparator.comparingLong(ActiveSubAgent::startedAtMillis)).toList();
    }

    /**
     * Queues a steering message for a running sub-agent of the chat, applied after its current round of tool calls.
     *
     * @param agent its label as listed by {@link #activeSubAgents} ({@code explore #2}; case and spaces are ignored), or
     *              just its type ({@code explore}) when only one of that type is running
     * @return the label of the sub-agent that got the message
     * @throws IllegalArgumentException when no running sub-agent matches, or several do
     */
    public String steer(String chatId, String agent, String text) {
        String key = squash(agent);
        List<ActiveSubAgent> running = activeSubAgents(chatId);
        List<ActiveSubAgent> hits = running.stream().filter(a -> squash(a.label()).equals(key)).toList();
        if (hits.isEmpty()) {
            hits = running.stream().filter(a -> squash(a.label()).replaceAll("#\\d+$", "").equals(key)).toList();
        }
        if (hits.isEmpty()) {
            throw new IllegalArgumentException("No running sub-agent '" + agent + "'" + (running.isEmpty()
                    ? " (none is running)" : " (running: " + labels(running) + ")"));
        }
        if (hits.size() > 1) {
            throw new IllegalArgumentException("'" + agent + "' is ambiguous (running: " + labels(hits) + ")");
        }
        String label = hits.get(0).label();
        var queue = steering.get(label);
        EventSink sink = parentSinks.get(label);
        if (queue == null || sink == null) { // it finished between the lookup and now
            throw new IllegalArgumentException("Sub-agent '" + label + "' has just finished");
        }
        queue.add(text);
        sink.emit("steer_queued", deps.mapper().createObjectNode().put("text", text).put("kind", "steer")
                .put("agentId", label));
        return label;
    }

    private static String squash(String s) {
        return s.replaceAll("\\s+", "").toLowerCase(java.util.Locale.ROOT);
    }

    private static String labels(List<ActiveSubAgent> agents) {
        return agents.stream().map(ActiveSubAgent::label).collect(java.util.stream.Collectors.joining(", "));
    }

    /**
     * Sub-agent used by the fan-out tool, in the mode the chat is in. Returns the final answer text. The transcript
     * stays out of the chat log and goes to the run audit trail; its token usage is billed to the chat.
     */
    public String run(SubAgentRequest request) {
        return runAgent(request, deps.attendanceOf(request.chatId()), null, null).answer();
    }

    /** How one run of an agent ended: nothing is thrown for a failed or incomplete run, the caller decides. */
    private record Ran(String text, AgentLoop.Outcome outcome, String failure, SubAgentIncompleteException incomplete,
                       Usage usage) {
        /** The answer; a failed or incomplete run throws, as the fan-out tool reports it. */
        String answer() {
            if (failure != null) throw new IllegalStateException(failure);
            if (incomplete != null) throw incomplete;
            return text;
        }
    }

    /**
     * One synchronous run for the caller of {@code AgentHarness.execute}: one task in a chat, in the loop of {@code agentType}
     * with the user's tools, permissions and role. Nobody can answer: a call that would ask is denied, or collected (see {@link RunRequest.Approvals}). The wall
     * clock timeout cancels the run, which cascades to its sub-agents and scripts.
     */
    public RunResult execute(String chatId, RunRequest request, AgentDefinition agentType) {
        return offer.limited(chatId, request.toolLimit(),
                () -> deps.inChatScope(chatId, () -> executeInScope(chatId, request, agentType)));
    }

    private RunResult executeInScope(String chatId, RunRequest request, AgentDefinition agentType) {
        org.kendar.llm.harness.llm.CancelToken token = new org.kendar.llm.harness.llm.CancelToken();
        RunTrace trace = new RunTrace();
        RunAttendance attendance = request.approvals() == RunRequest.Approvals.COLLECT ? RunAttendance.COLLECT
                : RunAttendance.UNATTENDED;
        request.approved().forEach(t -> deps.approvals().grant(chatId, t));
        String prompt = request.system() == null ? request.prompt()
                : request.system() + "\n\n" + request.prompt();
        java.util.concurrent.atomic.AtomicBoolean timedOut = new java.util.concurrent.atomic.AtomicBoolean();
        SubAgentRequest sub = new SubAgentRequest(chatId, null, prompt, agentType, PermissionMode.DEFAULT,
                new AgentRun(EventSink.NOOP, token), Uuids.v7String());
        java.util.concurrent.ExecutorService worker = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        try {
            java.util.concurrent.Future<Ran> f = worker.submit(org.kendar.llm.harness.auth.CallerScope.wrapCallable(
                    () -> runAgent(sub, attendance, request.maxTurns(), trace)));
            Ran ran = null;
            Throwable crash = null;
            try {
                ran = f.get(request.timeout().toNanos(), java.util.concurrent.TimeUnit.NANOSECONDS);
            } catch (java.util.concurrent.TimeoutException e) {
                timedOut.set(true);
                token.kill();
                try { // the cancel reaches the model call, sub-agents and scripts: give them a moment to end
                    ran = f.get(TIMEOUT_GRACE.toNanos(), java.util.concurrent.TimeUnit.NANOSECONDS);
                } catch (java.util.concurrent.TimeoutException late) {
                    f.cancel(true);
                } catch (java.util.concurrent.ExecutionException | InterruptedException ended) {
                    // the cancelled run ended with a failure: reported as the timeout it is
                    if (ended instanceof InterruptedException) Thread.currentThread().interrupt();
                }
            } catch (java.util.concurrent.ExecutionException e) {
                crash = e.getCause() != null ? e.getCause() : e;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                token.kill();
                f.cancel(true);
                crash = e;
            }
            // a missing login is not an outcome of the run: the caller has to connect, then run again
            if (crash instanceof org.kendar.llm.harness.auth.LoginRequiredException login) throw login;
            return result(ran, crash, timedOut.get(), trace);
        } finally {
            worker.shutdownNow();
        }
    }

    /** How long a cancelled (timed out) run gets to wind down before the result is returned anyway. */
    private static final java.time.Duration TIMEOUT_GRACE = java.time.Duration.ofSeconds(5);

    private static RunResult result(Ran ran, Throwable crash, boolean timedOut, RunTrace trace) {
        List<RunResult.ToolCall> calls = trace.calls();
        String text = ran == null ? "" : ran.text();
        Usage usage = ran == null ? Usage.ZERO : ran.usage();
        if (timedOut) return new RunResult(text, RunStatus.TIMEOUT, usage, trace.turns, calls);
        if (calls.stream().anyMatch(c -> c.outcome() == RunResult.Outcome.APPROVAL_REQUIRED)) {
            return new RunResult(text, RunStatus.DENIED, usage, trace.turns, calls); // the caller asks, then runs again
        }
        if (crash != null || ran.failure() != null) {
            String why = crash != null ? String.valueOf(crash.getMessage()) : ran.failure();
            return new RunResult(text.isBlank() ? why : text, RunStatus.ERROR, usage, trace.turns, calls);
        }
        boolean completed = ran.outcome() == AgentLoop.Outcome.COMPLETED;
        boolean lastDenied = !calls.isEmpty() && calls.get(calls.size() - 1).outcome() == RunResult.Outcome.DENIED;
        boolean anyRan = calls.stream().anyMatch(c -> c.outcome() == RunResult.Outcome.OK);
        RunStatus status;
        if (lastDenied && (!completed || !anyRan)) status = RunStatus.DENIED;
        else if (completed) status = RunStatus.OK;
        else if (ran.outcome() == AgentLoop.Outcome.MAX_TURNS) status = RunStatus.TURN_LIMIT;
        else status = RunStatus.ERROR;
        return new RunResult(text, status, usage, trace.turns, calls);
    }

    private Ran runAgent(SubAgentRequest request, RunAttendance attendance, Integer maxTurns, RunTrace trace) {
        String chatId = request.chatId();
        String toolUseId = request.toolUseId();
        String prompt = request.prompt();
        AgentDefinition agentType = request.agentType();
        PermissionMode parentMode = request.parentMode();
        AgentRun run = request.run();
        var config = deps.config();
        var sessions = deps.sessions();
        var sandbox = deps.sandbox();
        ArrayNode messages = deps.mapper().createArrayNode();
        int[] inherited = {0};
        if (agentType != null && agentType.inheritContext()) inherited[0] = copyParentContext(chatId, messages);
        boolean readOnly = agentType != null && agentType.readOnly();
        boolean stack = config.useContextStack();
        String roleNote = Prompts.load("subagent-suffix.md")
                + (readOnly ? "\n\n" + Prompts.load("subagent-readonly-suffix.md") : "")
                + (agentType == null || agentType.prompt().isBlank() ? "" : "\n\n" + agentType.prompt());
        ObjectNode user = messages.addObject();
        user.put("role", "user");
        // context stack: the role text cannot go into the system prompt (it would change the shared prefix)
        user.putArray("content").addObject().put("type", "text")
                .put("text", stack ? roleNote + "\n\nTask:\n" + prompt : prompt);
        ModelClient client = agentType != null && agentType.model() != null ? agentType.model() : deps.model();
        if (agentType != null && agentType.temperature() != null) {
            client = new TemperatureModelClient(client, agentType.temperature());
        }
        if (agentType != null && agentType.thinking() != null) {
            client = new ThinkingModelClient(client, agentType.thinking());
        }

        PermissionMode mode = readOnly ? PermissionMode.PLAN : (parentMode == null ? PermissionMode.DEFAULT : parentMode);
        List<HarnessTool> tools;
        String extra;
        String pinned;
        StackFrame frame = null;
        if (stack) {
            // same pinned text, system prompt, mode note and tool list as the parent: the request continues its prefix
            ChatSessionData session = sessions.get(chatId);
            PermissionMode pm = parentMode == null ? PermissionMode.parse(session.mode()) : parentMode;
            String scratch = scratchId(session.agentId());
            ToolContext pctx = new ToolContext(chatId, sandbox.workDir(chatId), sandbox.scratchDir(chatId, scratch),
                    pm == PermissionMode.PLAN, null, pm, null, sandbox.files(chatId, scratch));
            tools = offer.chatTools(chatId, "");
            extra = deps.systemPromptFor(chatId) + modeNote.of(pm, pctx);
            pinned = sessions.pinnedPrefix(session);
            Set<String> contextTools = new HashSet<>();
            offer.fixedTools(chatId).forEach(t -> contextTools.add(t.name()));
            frame = new StackFrame(extra, t -> {
                if (contextTools.contains(t.name())) return true;
                if (t == deps.subAgentTool() || t == deps.requestToolGroup()) return false;
                if (readOnly && t.kind() != ToolKind.READ_ONLY) return false;
                return agentType == null || agentType.tools().isEmpty() || agentType.tools().contains(t.name());
            });
        } else {
            // the registry holds neither task nor request_tool_group: sub-agents never see them
            tools = new ArrayList<>(deps.toolSelector().select(chatId, prompt,
                    deps.registry().all().stream().filter(t -> !readOnly || t.kind() == ToolKind.READ_ONLY)
                            .filter(t -> agentType == null || agentType.tools().isEmpty()
                                    || agentType.tools().contains(t.name()))
                            .toList()));
            tools.addAll(offer.fixedTools(chatId));
            // the user's tool filter, as for the main agent (the stack branch inherits the filtered list)
            UserPolicy policy = deps.identity().policyOf(chatId);
            tools.removeIf(t -> !policy.allows(t));
            tools.removeIf(t -> !sessions.chatAllowsTool(chatId, t.name()));
            tools.removeIf(t -> !offer.runAllows(chatId, t.name()));
            offer.chatSkills(chatId, tools, policy);
            extra = deps.systemPromptFor(chatId) + "\n\n" + roleNote;
            pinned = "chatId=" + chatId + "; subagent";
        }
        List<HarnessTool> subTools = tools;
        // a model failure inside the sub-agent must reach SubAgentTool as a failure, not an empty "ok" result
        String[] failure = {null};
        String[] warning = {null};
        Usage[] used = {Usage.ZERO};
        String[] agentLabel = {""};
        EventSink parentSink = run == null ? EventSink.NOOP : run.sink();
        BooleanSupplier cancelled = run == null ? () -> false : run.cancelled();
        EventSink errors = (type, data) -> {
            if (trace != null) trace.event(type, data);
            if ("approval_unavailable".equals(type)) {
                // recorded by the trace of a synchronous run, nothing for the parent
            } else if ("permission_denied".equals(type) || "approval_request".equals(type) || "login_required".equals(type)
                    || ContentWarnings.EVENT.equals(type)) parentSink.emit(type, data);
            else if ("tool_call".equals(type)) {
                // the panel of running agents shows what each one is doing now
                parentSink.emit("subagent_activity", deps.mapper().createObjectNode()
                        .put("agentId", agentLabel[0]).put("kind", "tool").put("tool", data.path("name").asText(""))
                        .put("text", brief(data.path("input").toString())));
            } else if ("text".equals(type)) {
                parentSink.emit("subagent_activity", deps.mapper().createObjectNode()
                        .put("agentId", agentLabel[0]).put("kind", "text").put("text", brief(data.path("text").asText(""))));
            } else if ("tool_result".equals(type)) {
                parentSink.emit("subagent_activity", deps.mapper().createObjectNode()
                        .put("agentId", agentLabel[0]).put("kind", "result").put("tool", data.path("name").asText(""))
                        .put("isError", data.path("isError").asBoolean()).put("text", brief(data.path("output").asText(""))));
            } else if ("steer_applied".equals(type)) {
                // the user's message reached this sub-agent: shown on the parent's stream, tagged with the agent
                parentSink.emit(type, ((ObjectNode) data.deepCopy()).put("agentId", agentLabel[0]));
            } else if ("error".equals(type)) failure[0] = data.path("message").asText("sub-agent failed");
            else if ("warning".equals(type)) warning[0] = data.path("message").asText(null);
            else if ("usage".equals(type)) {
                used[0] = used[0].plus(new Usage(data.path("inputTokens").asLong(), data.path("outputTokens").asLong(),
                        data.path("cacheReadTokens").asLong(), data.path("cacheCreationTokens").asLong(),
                        data.path("reasoningTokens").asLong(), data.path("estimatedReasoningTokens").asLong(),
                        data.path("costUsd").asDouble(), data.path("unpricedTurns").asInt()));
            }
        };
        AgentLoop.LoopResult result = new AgentLoop.LoopResult("", AgentLoop.Outcome.FAILED);
        SubAgentIncompleteException incomplete = null;
        String agentName = agentType == null ? AgentCatalog.DEFAULT : agentType.name();
        String label = agentName + " #" + seq.incrementAndGet();
        HookResult entering = deps.hooks().run(HookContext.before(HookEvent.PRE_AGENT, chatId, agentName, prompt));
        if (entering.denied()) throw new org.kendar.llm.harness.error.ToolRefusedException("Sub-agent blocked by a hook: " + entering.denyReason());
        agentLabel[0] = label;
        var queue = new java.util.concurrent.ConcurrentLinkedQueue<String>();
        AgentLoop.Inbox inbox = new AgentLoop.Inbox() {
            @Override
            public String pollSteering() {
                return queue.poll();
            }

            @Override
            public String pollFollowUp() {
                return null;
            }
        };
        steering.put(label, queue);
        parentSinks.put(label, parentSink);
        active.put(label, new ActiveSubAgent(label, chatId, prompt, System.currentTimeMillis()));
        activeChanged(chatId);
        parentSink.emit("subagent_started", deps.mapper().createObjectNode().put("agentId", label)
                .put("agent", agentName).put("prompt", prompt));
        try {
            result = loop.apply(new LoopRequest(chatId, messages, () -> subTools, pinned, extra, mode, errors,
                    cancelled, false, attendance, agentName, client, inherited, label, inbox, frame, maxTurns, trace));
            if (failure[0] == null) incomplete = incomplete(result, warning[0]);
        } catch (RuntimeException e) { // boundary: sub-agent boundary: remember the failure, rethrown unchanged
            if (failure[0] == null) failure[0] = String.valueOf(e.getMessage());
            throw e;
        } finally {
            active.remove(label);
            steering.remove(label);
            parentSinks.remove(label);
            activeChanged(chatId);
            parentSink.emit("subagent_finished", deps.mapper().createObjectNode().put("agentId", label)
                    .put("ok", failure[0] == null && incomplete == null));
            // untrusted output the sub-agent read reaches the parent through the result of its task call
            taint.passToParent(chatId, ToolPairingRepair.toolUseIds(messages), toolUseId);
            String answer = result.text();
            String outcome = failure[0] != null ? failure[0]
                    : incomplete != null ? answer + "\n[" + incomplete.getMessage() + "]" : answer;
            deps.hooks().run(HookContext.after(HookEvent.POST_AGENT, chatId, agentName, outcome,
                    failure[0] != null || incomplete != null));
            sessions.addUsage(chatId, used[0]);
            record(request.runId(), chatId, toolUseId, prompt, messages, outcome,
                    failure[0] != null ? "failed" : incomplete != null ? incomplete.status() : "ok", used[0]);
        }
        return new Ran(result.text(), result.outcome(), failure[0], incomplete, used[0]);
    }

    /** The exception that reports a sub-agent run that ended without a final answer; null when it completed. */
    /** A one-line, bounded excerpt for the activity view of a running sub-agent. */
    private static String brief(String s) {
        String one = s == null ? "" : s.replaceAll("\\s+", " ").strip();
        return one.length() > 300 ? one.substring(0, 299) + "…" : one;
    }

    private static SubAgentIncompleteException incomplete(AgentLoop.LoopResult r, String warning) {
        String why = warning != null ? warning : switch (r.outcome()) {
            case TRUNCATED -> "The response was cut off";
            case REFUSED -> "The model declined to answer (refusal)";
            case MAX_TURNS -> "Stopped at the turn limit";
            case CANCELLED -> "Cancelled by the user";
            case STUCK -> "Stopped: the sub-agent kept repeating itself";
            case UNVERIFIED -> "Finished, but the stop check still fails";
            default -> "Ended without a final answer";
        };
        return switch (r.outcome()) {
            case COMPLETED -> null;
            case REFUSED -> new SubAgentIncompleteException("refused", r.text(), why);
            case STUCK -> new SubAgentIncompleteException("stuck", r.text(), why);
            case UNVERIFIED -> new SubAgentIncompleteException("unverified", r.text(), why);
            case CANCELLED -> new SubAgentIncompleteException("cancelled", r.text(), "Cancelled by the user");
            default -> new SubAgentIncompleteException("partial", r.text(), why);
        };
    }

    /** Directory-safe agent id: the scratch dir of an agent is named after it. */
    public static String scratchId(String agent) {
        String id = agent == null ? "" : agent.replaceAll("[^A-Za-z0-9._-]", "_").replace("..", "_");
        if (id.length() > 64) id = id.substring(0, 64);
        return id.isEmpty() ? "agent" : id;
    }

    private void record(String runId, String chatId, String toolUseId, String prompt, ArrayNode messages,
                        String answer, String status, Usage usage) {
        try {
            deps.subAgentRunLog().record(new SubAgentRunData(runId, chatId, toolUseId, prompt,
                    deps.sessions().toJsonLines(messages), answer, status, usage.inputTokens(),
                    usage.outputTokens(), usage.cacheReadTokens(), usage.cacheCreationTokens(), Instant.now()));
        } catch (RuntimeException e) { // boundary: recording a run is best effort
            log.warn("Cannot record sub-agent run for chat {}: {}", chatId, e.getMessage());
        }
    }

    /**
     * Copies the parent's persisted messages into {@code into}, without the assistant message whose tool calls are still
     * pending (the task call itself), and closes the copy with a short assistant message so the agent's own first
     * message can be a user turn. @return number of messages copied
     */
    private int copyParentContext(String chatId, ArrayNode into) {
        ChatSessionData session = deps.sessions().get(chatId);
        ArrayNode parent = deps.context().inheritedView(chatId, session.agentId(), deps.sessions().messages(session));
        int end = parent.size();
        if (end > 0 && "assistant".equals(parent.get(end - 1).path("role").asText())) end--;
        if (end == 0) return 0;
        for (int i = 0; i < end; i++) into.add(parent.get(i).deepCopy());
        into.addObject().put("role", "assistant").putArray("content").addObject().put("type", "text")
                .put("text", "Delegating the next request to a sub-agent.");
        return into.size();
    }
}
