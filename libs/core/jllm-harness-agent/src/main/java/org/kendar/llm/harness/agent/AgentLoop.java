package org.kendar.llm.harness.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.HarnessConfig;
import org.kendar.llm.harness.HarnessMetrics;
import org.kendar.llm.harness.Prompts;
import org.kendar.llm.harness.auth.CallerScope;
import org.kendar.llm.harness.auth.HarnessPrincipal;
import org.kendar.llm.harness.auth.Identity;
import org.kendar.llm.harness.auth.RunLimits;
import org.kendar.llm.harness.context.CompactResult;
import org.kendar.llm.harness.context.ContextStrategy;
import org.kendar.llm.harness.context.ContextTurn;
import org.kendar.llm.harness.context.ContextView;
import org.kendar.llm.harness.context.RequestPrefix;
import org.kendar.llm.harness.context.ToolResultPruner;
import org.kendar.llm.harness.hooks.HookContext;
import org.kendar.llm.harness.hooks.HookEvent;
import org.kendar.llm.harness.hooks.HookResult;
import org.kendar.llm.harness.hooks.Hooks;
import org.kendar.llm.harness.instructions.ScopedInstructions;
import org.kendar.llm.harness.llm.CancelToken;
import org.kendar.llm.harness.llm.ModelClient;
import org.kendar.llm.harness.llm.Usage;
import org.kendar.llm.harness.permission.ApprovalService;
import org.kendar.llm.harness.permission.PermissionGate;
import org.kendar.llm.harness.permission.PermissionMode;
import org.kendar.llm.harness.permission.ToolClassifier;
import org.kendar.llm.harness.sandbox.SandboxExecutor;
import org.kendar.llm.harness.session.ChatSessionData;
import org.kendar.llm.harness.session.ChatSessionService;
import org.kendar.llm.harness.session.SubAgentRunLog;
import org.kendar.llm.harness.tools.HarnessTool;
import org.kendar.llm.harness.tools.HarnessToolRegistry;
import org.kendar.llm.harness.tools.JsonSchemaToolInputValidator;
import org.kendar.llm.harness.tools.ToolContext;
import org.kendar.llm.harness.tools.ToolInputValidator;
import org.kendar.llm.harness.util.Uuids;

import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** ReAct loop: compact → model → (tool_use → gate/approval → execute → tool_result)* until a non-tool_use stop. */
public class AgentLoop {
    /** Opens the user message that asks the model to continue a response cut off at max_tokens. */
    static final String CONTINUE_NOTE = "[harness: response cut off]";
    /** Cut-off text responses continued in a row before the run stops. */
    static final int MAX_CONTINUATIONS = 3;
    /** Opens the user message that re-enters the loop after a STOP hook vetoed the stop. */
    static final String VERIFY_NOTE = "The stop check failed. Fix the problem and finish again. If it cannot be fixed "
            + "with what you have, stop and say what is missing; do not invent files or content.";
    /** Result of a call the user rejected. */
    public static final String REJECTED = "User rejected. Do not retry. Tell the user and ask how to proceed.";
    /** Result of a call identical to one the user rejected earlier in the run: the user is not asked again. */
    public static final String REJECTED_AGAIN = "User already rejected. Do not retry. Tell the user and ask how to proceed.";

    /**
     * Everything the loop works with. Null values mean the default: no hooks, no classifier, the anonymous identity,
     * no harness or built-in file tools, no scoped instructions, the JSON schema validator, no noise pruner.
     *
     * @param requestToolGroup  on-demand tool groups; null disables them
     * @param subAgentRunLog    audit trail of sub-agent runs
     * @param systemPrompt      static system text sent with every request
     * @param hooks             callbacks around prompts and tool calls
     * @param classifier        in auto mode decides whether a tool call may run unasked; null = auto mode never asks
     * @param identity          who the calls of each chat are made for: per-user tools and approval
     * @param harnessTools      offered in every request next to the context strategy's (the todo tools when enabled)
     * @param builtinFileTools  built-in file tools (compared by identity): free from a script
     * @param scopedInstructions adds the instruction files of the directories the file tools work in; null = off
     * @param inputValidator    checks the arguments of tool calls
     * @param noisePruner       removes no-information shell commands from the context after each main-agent run
     * @param runPolicy         process level switches (unattended, skip permissions); null = {@link RunPolicy#NORMAL}
     * @param documentExtensions extensions of the files a document reader turns into text; null = none
     * @param verificationDigest fingerprint of the stored settings that drive the stop check, read at the start of a
     *                          run and again when it ends: a difference makes the run {@code UNVERIFIED}; null = not
     *                          watched
     */
    public record Deps(HarnessConfig config, ModelClient model, ContextStrategy context, ToolSelector toolSelector,
                       PermissionGate gate, ApprovalService approvals, ChatSessionService sessions,
                       SandboxExecutor sandbox, HarnessToolRegistry registry, SubAgentTool subAgentTool,
                       RequestToolGroupTool requestToolGroup, SubAgentRunLog subAgentRunLog, ObjectMapper mapper,
                       HarnessMetrics metrics, String systemPrompt, Hooks hooks, ToolClassifier classifier,
                       Identity identity, Collection<HarnessTool> harnessTools,
                       Collection<HarnessTool> builtinFileTools, ScopedInstructions scopedInstructions,
                       ToolInputValidator inputValidator, ToolResultPruner noisePruner, StuckJudge stuckJudge,
                       RunPolicy runPolicy, java.util.function.Supplier<List<String>> documentExtensions,
                       java.util.function.Supplier<String> verificationDigest,
                       java.util.function.Supplier<RunLimits> globalLimits) {
        public Deps {
            systemPrompt = systemPrompt == null ? "" : systemPrompt;
            hooks = hooks == null ? Hooks.NONE : hooks;
            identity = identity == null ? Identity.ANONYMOUS : identity;
            harnessTools = harnessTools == null ? List.of() : List.copyOf(harnessTools);
            Set<HarnessTool> files = Collections.newSetFromMap(new IdentityHashMap<>());
            if (builtinFileTools != null) files.addAll(builtinFileTools);
            builtinFileTools = files;
            inputValidator = inputValidator == null ? new JsonSchemaToolInputValidator() : inputValidator;
            runPolicy = runPolicy == null ? RunPolicy.NORMAL : runPolicy;
            documentExtensions = documentExtensions == null ? List::of : documentExtensions;
            if (globalLimits == null) {
                RunLimits fixed = RunLimits.of(java.time.Duration.ofSeconds(RunLimits.DEFAULT_SUB_AGENT_TIMEOUT_SECONDS),
                        java.time.Duration.ofSeconds(RunLimits.DEFAULT_SUB_AGENT_BATCH_TIMEOUT_SECONDS),
                        config.loop().turnExtension());
                globalLimits = () -> fixed;
            }
        }

        /** The limits of the chat's run: the user's override over the live global ones, read at each call. */
        public RunLimits limitsOf(String chatId) {
            return identity.policyOf(chatId).limits().over(globalLimits.get());
        }

        /** Who can answer the permission questions of a chat: nobody when the process or the user's role is unattended. */
        public RunAttendance attendanceOf(String chatId) {
            return runPolicy.unattended() || identity.policyOf(chatId).unattended()
                    ? RunAttendance.UNATTENDED : RunAttendance.ATTENDED;
        }

        /**
         * Runs the work with the owner of the chat as the current user (see {@link CallerScope}); a chat without an
         * owner, or an unknown one, runs with no user.
         */
        public <T> T inChatScope(String chatId, java.util.function.Supplier<T> work) {
            HarnessPrincipal owner = sessions.find(chatId).map(ChatSessionData::principal)
                    .map(HarnessPrincipal::of).orElse(null);
            return CallerScope.call(owner, work);
        }

        /** The system text of a chat: the static one, then the instructions of the chat's role and user. */
        public String systemPromptFor(String chatId) {
            String own = identity.policyOf(chatId).instructionsText();
            return own.isBlank() ? systemPrompt : systemPrompt + "\n\n" + own;
        }
    }

    /**
     * How a run of the loop ended. {@code STUCK}: the stuck detector stopped a repeating agent; {@code UNVERIFIED}: a
     * STOP hook kept vetoing the stop and the re-entries ran out.
     */
    public enum Outcome { COMPLETED, TRUNCATED, REFUSED, MAX_TURNS, CANCELLED, FAILED, STUCK, UNVERIFIED }

    /** Final text of a run of the loop and how it ended. */
    record LoopResult(String text, Outcome outcome) {
    }

    /**
     * Messages typed while a run is active. Steering is applied at the next turn boundary (after the current round of
     * tool calls, or as the next turn when the answer in progress is final); a follow-up only when the agent would
     * otherwise finish.
     */
    public interface Inbox {
        /** @return the next queued steering message, or null */
        String pollSteering();

        /** @return the next queued follow-up, or null */
        String pollFollowUp();
    }

    private final Deps deps;
    private final TaintTracker taint;
    private final RunGuards guards;
    private final ToolOffer offer;
    private final ToolExecutor toolExecutor;
    private final TurnInjections injections;
    private final ModeNote modeNote;
    private final ModelTurn modelTurn;
    private final ToolRound toolRound;
    private final SubAgentRunner subAgents;

    public AgentLoop(Deps deps) {
        this.deps = Objects.requireNonNull(deps);
        this.taint = new TaintTracker(deps.sessions());
        this.guards = new RunGuards(deps);
        this.offer = new ToolOffer(deps);
        this.toolExecutor = new ToolExecutor(deps, offer, guards, taint);
        this.injections = new TurnInjections(deps);
        this.modeNote = new ModeNote(deps.sandbox());
        this.modelTurn = new ModelTurn(deps, guards, injections, taint);
        this.toolRound = new ToolRound(deps, toolExecutor, guards, injections);
        this.subAgents = new SubAgentRunner(deps, offer, taint, modeNote, this::loop);
    }

    /** Taint state of the chats: untrusted tool output in the context. */
    public TaintTracker taint() {
        return taint;
    }

    /** The rejected calls and the changes of the current runs. */
    public RunGuards guards() {
        return guards;
    }

    /** Runs the tool calls of the model; holds the per-chat validation mode. */
    /** The one entry point that makes the owner of {@code chatId} the current user for the work (see {@link CallerScope}). */
    public <T> T inChatScope(String chatId, java.util.function.Supplier<T> work) {
        return deps.inChatScope(chatId, work);
    }

    public ToolExecutor toolExecutor() {
        return toolExecutor;
    }

    /** The messages and instruction files added to the log between turns. */
    public TurnInjections injections() {
        return injections;
    }

    /** Sub-agents and agent tasks. */
    public SubAgentRunner subAgents() {
        return subAgents;
    }

    /** Where the loop's instrumentation goes. */
    public HarnessMetrics metrics() {
        return deps.metrics();
    }

    /**
     * Runs one user turn of a persisted chat to completion.
     *
     * @param inbox messages typed while the run is active; null = none
     * @return how the run ended; {@code FAILED} when a hook blocked the prompt or the agent
     */
    public Outcome run(String chatId, String userText, EventSink sink, BooleanSupplier cancelled, Inbox inbox) {
        var hooks = deps.hooks();
        var mapper = deps.mapper();
        var sessions = deps.sessions();
        HookResult prompt = hooks.run(HookContext.prompt(chatId, userText));
        if (prompt.denied()) {
            sink.emit("warning", mapper.createObjectNode()
                    .put("message", "Prompt blocked by a hook: " + prompt.denyReason()));
            return Outcome.FAILED;
        }
        HookResult entering = hooks.run(HookContext.before(HookEvent.PRE_AGENT, chatId, HookContext.MAIN, userText));
        if (entering.denied()) {
            sink.emit("warning", mapper.createObjectNode()
                    .put("message", "Agent blocked by a hook: " + entering.denyReason()));
            return Outcome.FAILED;
        }
        ChatSessionData session = sessions.get(chatId);
        // the saves of this run are refused once another writer (a node that took the run over) changed the log
        ArrayNode messages = sessions.runMessages(session);
        try {
            ObjectNode user = messages.addObject();
            user.put("role", "user");
            ArrayNode content = user.putArray("content");
            content.addObject().put("type", "text").put("text", userText);
            if (prompt.addedContext() != null) {
                content.addObject().put("type", "text").put("text", prompt.addedContext());
            }
            sessions.saveMessages(chatId, messages);
            // untrusted output read earlier keeps gating side effects while it is still in the context
            taint.prune(chatId, messages, true);
            return drive(chatId, userText, session, messages, sink, cancelled, inbox);
        } finally {
            sessions.endRun(chatId);
        }
    }

    /** Runs the main agent over the stored log to the end of the turn (after the user message was added). */
    private Outcome drive(String chatId, String userText, ChatSessionData session, ArrayNode messages, EventSink sink,
                          BooleanSupplier cancelled, Inbox inbox) {
        var hooks = deps.hooks();
        var mapper = deps.mapper();
        var sessions = deps.sessions();
        String answer = "";
        boolean failed = true;
        Outcome outcome;
        try {
            // the role's modes limit the run, whatever mode the chat holds
            PermissionMode mode = deps.identity().policyOf(chatId).clampMode(PermissionMode.parse(session.mode()));
            LoopResult r = loop(new LoopRequest(chatId, messages, () -> offer.chatTools(chatId, userText),
                    sessions.pinnedPrefix(session), deps.systemPromptFor(chatId), mode, sink,
                    cancelled, true, deps.attendanceOf(chatId), HookContext.MAIN, deps.model(), new int[]{0}, null, inbox,
                    null, null, null));
            answer = r.text();
            outcome = r.outcome();
            failed = false;
        } finally {
            hooks.run(HookContext.after(HookEvent.POST_AGENT, chatId, HookContext.MAIN, answer, failed));
            // changes the last round left (a cancel, a stop, per-step snapshots off): stored at the end of the run
            guards.snapshotIfChanged(chatId, messages.size(), "run-end");
        }
        if (PermissionMode.parse(sessions.get(chatId).mode()) == PermissionMode.PLAN && !answer.isBlank()) {
            sink.emit("plan_ready", mapper.createObjectNode().put("message",
                    "Plan ready. Type /edit to let the agent change files, or /auto to run without asking."));
        }
        if (deps.noisePruner() != null) deps.noisePruner().afterTurn(chatId);
        return outcome;
    }

    /**
     * What a node that takes over a run knows of it.
     *
     * @param from         the node that ran it and died
     * @param start        the number of messages of the chat before the run's user message
     * @param snapshotStep the step of the snapshot the workspace matched at the last boundary between tool calls the
     *                     dead node passed; null when it may have differed from every snapshot
     */
    public record Failover(String from, long start, Long snapshotStep) {
    }

    /** Result of a tool call the dead node did not finish; a read-only one changed nothing. */
    static final String INTERRUPTED_READ = "Not finished: the server running this call stopped and another one took "
            + "over the run. Nothing was changed. Call it again if you still need it.";
    /** Result of an interrupted file edit when the workspace was put back to before the step. */
    static final String INTERRUPTED_EDIT_RESTORED = "Not applied: the server running this call stopped and another one "
            + "took over the run. The workspace was put back to how it was before this step. Call it again.";
    /** Result of an interrupted file edit when the workspace was left as it was. */
    static final String INTERRUPTED_EDIT = "Interrupted: the server running this call stopped and another one took "
            + "over the run. The edit may have been applied in full, in part or not at all: check the file before "
            + "calling it again.";
    /** Result of an interrupted shell command, script, sub-agent or call to an outside service. */
    static final String INTERRUPTED_OTHER = "Interrupted: the server running this call stopped and another one took "
            + "over the run. It may have run in full, in part or not at all, and its effects outside the workspace "
            + "(network calls, messages sent, remote changes) may have happened. Check before running it again.";

    /**
     * Continues the run of a chat whose node died, on this node (see {@code AgentService}): from the stored log, which
     * holds every finished step. Calls the dead node did not finish (a trailing assistant message whose tool calls have
     * no results) are answered as interrupted, by kind: a read-only call changed nothing; a file edit was undone when
     * the workspace was put back to the snapshot of the last boundary ({@code snapshotStep}), else it may be applied in
     * part; a shell command, a script, a sub-agent or any other call may have had effects outside the workspace. The
     * model reads those results and decides; nothing is run again by itself. The workspace is put back only when the
     * dead node took a snapshot at its last boundary: otherwise it is left as it is. {@code PRE_AGENT} fires again
     * (plugins that keep a run open start a new one); the {@code PROMPT} hook does not (its context was stored).
     * <ul>
     *   <li>The user message was never stored: the run starts again ({@code restarted}).</li>
     *   <li>The final answer was stored already: nothing to continue ({@code finished}).</li>
     * </ul>
     * Raises {@code AUDIT} {@code run.failover} and counts it ({@link HarnessMetrics#failover}).
     *
     * @param userText the message that started the run
     */
    public Outcome resume(String chatId, String userText, Failover f, EventSink sink, BooleanSupplier cancelled,
                          Inbox inbox) {
        var sessions = deps.sessions();
        ChatSessionData session = sessions.get(chatId);
        // as in run: the saves of this run are refused once another writer changed the log
        ArrayNode messages = sessions.runMessages(session);
        try {
            return resume(chatId, userText, f, sink, cancelled, inbox, session, messages);
        } finally {
            sessions.endRun(chatId);
        }
    }

    private Outcome resume(String chatId, String userText, Failover f, EventSink sink, BooleanSupplier cancelled,
                           Inbox inbox, ChatSessionData session, ArrayNode messages) {
        var mapper = deps.mapper();
        var sessions = deps.sessions();
        if (messages.size() <= f.start() && !userText.equals(lastPlainUserText(messages))) {
            failedOver(chatId, f, sink, "restarted", false, 0);
            return run(chatId, userText, sink, cancelled, inbox);
        }
        JsonNode last = messages.isEmpty() ? null : messages.get(messages.size() - 1);
        List<JsonNode> open = new java.util.ArrayList<>();
        if (last != null && "assistant".equals(last.path("role").asText())) {
            for (JsonNode b : last.path("content")) if ("tool_use".equals(b.path("type").asText())) open.add(b);
            if (open.isEmpty()) {
                failedOver(chatId, f, sink, "finished", false, 0);
                // the dead node may have stopped before the snapshot of the end of its run
                guards.mayDiffer(chatId);
                guards.snapshotIfChanged(chatId, messages.size(), "run-end");
                return Outcome.COMPLETED;
            }
        }
        boolean restored = false;
        if (f.snapshotStep() != null) {
            try {
                restored = deps.sandbox().restoreSnapshot(chatId, f.snapshotStep());
            } catch (RuntimeException e) { // boundary: the run goes on with the workspace as it is
                sink.emit("warning", mapper.createObjectNode().put("message",
                        "The workspace could not be put back to the last step: " + e.getMessage()));
            }
        }
        guards.resumed(chatId, restored);
        if (!open.isEmpty()) {
            Map<String, HarnessTool> tools = new LinkedHashMap<>();
            for (HarnessTool t : offer.chatTools(chatId, userText)) tools.put(t.name(), t);
            ObjectNode results = mapper.createObjectNode().put("role", "user");
            ArrayNode content = results.putArray("content");
            for (JsonNode use : open) {
                String id = use.path("id").asText();
                String name = use.path("name").asText();
                String text = interrupted(tools.get(name), restored);
                content.add(ToolResults.of(mapper, id, text, true));
                sink.emit("tool_result", mapper.createObjectNode().put("id", id).put("name", name)
                        .put("isError", true).put("output", text));
            }
            messages.add(results);
            sessions.saveMessages(chatId, messages);
        }
        failedOver(chatId, f, sink, "resumed", restored, open.size());
        HookResult entering = deps.hooks().run(HookContext.before(HookEvent.PRE_AGENT, chatId, HookContext.MAIN, userText));
        if (entering.denied()) {
            sink.emit("warning", mapper.createObjectNode()
                    .put("message", "Agent blocked by a hook: " + entering.denyReason()));
            return Outcome.FAILED;
        }
        taint.prune(chatId, messages, true);
        return drive(chatId, userText, session, messages, sink, cancelled, inbox);
    }

    /** The result of a call the dead node did not finish, by what the tool may have changed. */
    private static String interrupted(HarnessTool tool, boolean restored) {
        if (tool == null || tool instanceof SubAgentTool) return INTERRUPTED_OTHER;
        return switch (tool.kind()) {
            case READ_ONLY -> INTERRUPTED_READ;
            case FILE_EDIT -> restored ? INTERRUPTED_EDIT_RESTORED : INTERRUPTED_EDIT;
            default -> INTERRUPTED_OTHER;
        };
    }

    /** The text of the newest user message that is not only tool results; null when none. */
    private static String lastPlainUserText(ArrayNode messages) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            JsonNode m = messages.get(i);
            if (!"user".equals(m.path("role").asText())) continue;
            if (m.path("content").isTextual()) return m.path("content").asText();
            for (JsonNode b : m.path("content")) {
                if ("text".equals(b.path("type").asText())) return b.path("text").asText();
            }
        }
        return null;
    }

    /** Tells the client, the audit trail and the metrics that this node took the run over. */
    private void failedOver(String chatId, Failover f, EventSink sink, String outcome, boolean restored,
                            int interrupted) {
        var mapper = deps.mapper();
        sink.emit("run_failover", mapper.createObjectNode().put("from", f.from()).put("outcome", outcome)
                .put("restored", restored).put("interrupted", interrupted));
        sink.emit("warning", mapper.createObjectNode().put("message", switch (outcome) {
            case "restarted" -> "The server running this chat stopped before your message was stored; it was sent "
                    + "again on another server.";
            case "finished" -> "The server running this chat stopped after the answer was stored.";
            default -> "The server running this chat stopped; the run goes on on another server from its last "
                    + "finished step" + (interrupted > 0 ? " (" + interrupted + " interrupted call"
                    + (interrupted == 1 ? "" : "s") + " reported to the agent)" : "") + ".";
        }));
        var principal = deps.identity().principalOf(chatId);
        ObjectNode event = mapper.createObjectNode();
        event.put("action", "run.failover");
        event.put("actor", principal == null ? null : principal.id());
        event.put("target", chatId);
        event.put("detail", "from node " + f.from() + ": " + outcome + (restored ? ", workspace restored to step "
                + f.snapshotStep() : "") + (interrupted > 0 ? ", " + interrupted + " interrupted call(s)" : ""));
        event.put("chatId", chatId);
        deps.hooks().run(HookContext.audit(event, "run.failover " + outcome));
        deps.metrics().failover(outcome);
    }

    /** Manual compaction of a persisted chat (the /compact command). */
    public CompactResult compact(String chatId, String focus) {
        var sessions = deps.sessions();
        var sandbox = deps.sandbox();
        ArrayNode messages = sessions.messages(sessions.get(chatId));
        ChatSessionData session = sessions.get(chatId);
        PermissionMode mode = PermissionMode.parse(session.mode());
        RequestPrefix prefix = null;
        if (sessions.hasToolGroups(chatId)) {
            String scratch = SubAgentRunner.scratchId(session.agentId());
            ToolContext t = new ToolContext(chatId, sandbox.workDir(chatId), sandbox.scratchDir(chatId, scratch),
                    mode == PermissionMode.PLAN, null, mode, null, sandbox.files(chatId, scratch));
            String extra = deps.systemPromptFor(chatId) + modeNote.of(mode, t);
            prefix = new RequestPrefix(sessions.pinnedPrefix(session), extra, offer.chatTools(chatId, ""),
                    deps.model(), !deps.config().parallelToolUse());
        }
        CompactResult r = deps.context().compactNow(new ContextTurn(chatId, session.agentId(), messages, null, null,
                prefix, null, null, u -> { deps.metrics().tokens(currentUser(), u); chargeBudget(u); sessions.addUsage(chatId, u); }, true), focus);
        if (r.changed()) sessions.saveMessages(chatId, messages);
        return r;
    }

    LoopResult loop(LoopRequest req) {
        String chatId = req.chatId();
        String agent = req.agent();
        String scratchId = req.persist() ? SubAgentRunner.scratchId(deps.sessions().get(chatId).agentId())
                : SubAgentRunner.scratchId(agent.length() > 26 ? agent.substring(0, 26) : agent) + "-" + Uuids.v7String();
        // the main agent's context state lives as long as the chat; a sub-agent's only for this run
        String contextKey = req.persist() ? deps.sessions().get(chatId).agentId() : scratchId;
        RunBudget budget = new RunBudget(req.maxTurns() != null ? req.maxTurns() : deps.config().maxTurns(),
                deps.config().loop().innerCallsPerTurn());
        try {
            if (req.maxTurns() != null) budget.fix(); // the caller's own budget is not the model's to raise
            return runLoop(req, scratchId, contextKey, budget);
        } finally {
            if (req.trace() != null) req.trace().turns = budget.turns();
            if (!req.persist()) deps.context().release(chatId, contextKey);
        }
    }

    private LoopResult runLoop(LoopRequest req, String scratchId, String contextKey, RunBudget budget) {
        var sink = req.sink();
        var cancelled = req.cancelled();
        var messages = req.messages();
        var sandbox = deps.sandbox();
        String chatId = req.chatId();
        LoopRunScope scope = toolExecutor.scope(req.mode(), sink, cancelled, req.attendance(), req.label(), budget);
        ToolContext tctx = new ToolContext(chatId, sandbox.workDir(chatId), sandbox.scratchDir(chatId, scratchId),
                req.mode() == PermissionMode.PLAN, null, req.mode(), new AgentRun(sink, cancelled, contextKey),
                sandbox.files(chatId, scratchId)).withScope(scope).withLinks(deps.config().externalLinks())
                .withUnconfined(!sandbox.confinesPaths())
                .withHosts(new ChatHostApprover(deps.approvals(), deps.metrics(), deps.mapper(), chatId, sink,
                        cancelled, req.attendance().asks(), req.label()));
        // the mode goes after the cached system prefix, so switching modes does not invalidate the prompt cache
        String turnExtra = req.frame() != null ? req.frame().turnExtra() : req.extra() + modeNote.of(req.mode(), tctx);
        if (deps.config().loop().completion().structured() && req.label() == null && req.frame() == null
                && req.mode() != PermissionMode.PLAN) {
            turnExtra += "\n\n" + Prompts.load("completion-format.md");
        }
        String agentName = req.label() == null ? HookContext.MAIN : req.label();
        LoopRun run = new LoopRun(req, contextKey, scope, tctx, turnExtra,
                cancelled instanceof CancelToken ct ? ct : CancelToken.NONE,
                new StuckDetector(deps.config().loop().stuck()), agentName, budget);
        guards.begin(chatId, agentName);
        while (!budget.exhausted() || guards.continueAfterLimit(budget, chatId, req.attendance().asks(), sink, cancelled,
                req.label())) {
            // a cancel before the turn starts is not a turn of the budget
            if (cancelled.getAsBoolean()) {
                sink.emit("cancelled", deps.mapper().createObjectNode());
                return new LoopResult(run.finalText, Outcome.CANCELLED);
            }
            budget.startTurn();
            List<HarnessTool> tools = req.toolSource().get();
            Map<String, HarnessTool> byName = new LinkedHashMap<>();
            Set<String> refused = new LinkedHashSet<>();
            tools.forEach(t -> {
                if (req.frame() == null || req.frame().allowed().test(t)) byName.put(t.name(), t);
                else refused.add(t.name());
            });
            scope.byName = byName;

            // a tool_use without its tool_result (an older log, a crash) makes every request fail: answer it now
            if (ToolPairingRepair.repair(messages, deps.mapper()) && req.persist()) {
                deps.sessions().saveMessages(chatId, messages);
            }
            if (req.persist()) taint.prune(chatId, messages, false);
            Consumer<Usage> spent = u -> {
                deps.metrics().tokens(currentUser(), u);
                chargeBudget(u);
                deps.sessions().addUsage(chatId, u);
            };
            RequestPrefix prefix = new RequestPrefix(req.pinned(), turnExtra, tools, req.client(),
                    !deps.config().parallelToolUse());
            ContextView view = deps.context().prepare(new ContextTurn(chatId, contextKey, messages, req.inherited(),
                    run.last, prefix, sink, cancelled, spent, req.persist()));
            if (view.logChanged() && req.persist()) deps.sessions().saveMessages(chatId, messages);

            ModelTurn.Reply reply = modelTurn.call(run, tools, prefix, view, spent);
            if (reply.done() != null) return reply.done();
            if (reply.retry()) {
                budget.refundTurn();
                continue;
            }
            ModelTurn.Step step = modelTurn.handle(run, reply.response());
            if (step.done() != null) return step.done();
            if (step.again()) continue;
            LoopResult stuck = toolRound.run(run, byName, refused, step.toolUses(), step.cut(), step.windowFull());
            if (stuck != null) return stuck;
        }
        sink.emit("warning", deps.mapper().createObjectNode()
                .put("message", "Stopped after " + budget.describe() + "."));
        return new LoopResult(run.finalText, Outcome.MAX_TURNS);
    }

    /** Adds the cost of a call made outside a model turn (summaries, compaction) to the current user's spend. */
    private void chargeBudget(Usage u) {
        deps.identity().budget().add(currentUser(), u.costUsd(), u.unpricedTurns());
    }

    /** The id of the user the current thread's scope runs for, or null. */
    private static String currentUser() {
        var caller = org.kendar.llm.harness.auth.CallerScope.current();
        return caller == null ? null : caller.id();
    }
}
