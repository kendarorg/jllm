package org.kendar.llm.harness;

import org.kendar.llm.harness.hooks.HookContext;
import org.kendar.llm.harness.hooks.HookResult;
import org.kendar.llm.harness.hooks.Hooks;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.kendar.llm.harness.agent.ActiveSubAgent;
import org.kendar.llm.harness.agent.AgentEvent;
import org.kendar.llm.harness.agent.AgentService;
import org.kendar.llm.harness.agent.RunExecutor;
import org.kendar.llm.harness.run.RunRequest;
import org.kendar.llm.harness.run.RunResult;
import org.kendar.llm.harness.agent.SubAgentRunner;
import org.kendar.llm.harness.commands.SlashCommands;
import org.kendar.llm.harness.context.CompactResult;
import org.kendar.llm.harness.context.ContextStrategy;
import org.kendar.llm.harness.context.ContextStrategyKind;
import org.kendar.llm.harness.integration.ExternalSources;
import org.kendar.llm.harness.llm.LimitedModelClient;
import org.kendar.llm.harness.llm.ModelClient;
import org.kendar.llm.harness.llm.ModelSwitch;
import org.kendar.llm.harness.llm.ProviderCatalog;
import org.kendar.llm.harness.llm.ProviderSettings;
import org.kendar.llm.harness.permission.ApprovalService;
import org.kendar.llm.harness.permission.PermissionRules;
import org.kendar.llm.harness.plugin.ServiceRegistry;
import org.kendar.llm.harness.safety.ContentWarnings;
import org.kendar.llm.harness.sandbox.SandboxExecutor;
import org.kendar.llm.harness.session.ChatSessionData;
import org.kendar.llm.harness.session.ChatSessionService;
import org.kendar.llm.harness.session.SubAgentRunLog;
import org.kendar.llm.harness.skills.SkillCatalog;
import org.kendar.llm.harness.tools.Checkpoints;
import org.kendar.llm.harness.tools.HarnessToolRegistry;
import org.kendar.llm.harness.tools.StorageQuota;
import org.kendar.llm.harness.tools.ValidationMode;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;

/**
 * Facade of the agent harness: owns one run per chat, persists chats through a
 * {@link org.kendar.llm.harness.session.ChatSessionStore}, and runs a ReAct loop over the standard tools plus the
 * tools injected by the consumer. Built by {@link AgentHarnessBuilder}.
 */
public final class AgentHarness {

    private final AgentService service;
    private final ChatSessionService sessions;
    private final HarnessToolRegistry registry;
    private final ExternalSources sources;
    private final SkillCatalog skills;
    private final SandboxExecutor sandbox;
    private final PermissionRules permissionRules;
    private final ContentWarnings contentWarnings;
    private final SubAgentRunLog subAgentRuns;
    private final org.kendar.llm.harness.state.StateStore stateStore;
    private final ContextStrategy context;
    private final HarnessConfig config;
    private final ProviderCatalog providers;
    private final ModelSwitch modelSwitch;
    private final ModelSwitch fastSwitch;
    private final int maxParallel;
    private final Checkpoints checkpoints;
    private final StorageQuota quota;
    private final ServiceRegistry services;
    private final HarnessAuth auth;
    private final Hooks hooks;
    private final HarnessMetrics metrics;
    private final RunExecutor runs;
    private final SlashCommands commands = new SlashCommands(this);
    /** The default provider of the settings last applied; the active model follows it while it is the default. */
    private volatile String defaultProvider;

    AgentHarness(HarnessParts parts) {
        this.service = parts.service();
        this.sessions = parts.sessions();
        this.registry = parts.registry();
        this.sources = parts.sources();
        this.skills = parts.skills();
        this.sandbox = parts.sandbox();
        this.permissionRules = parts.permissionRules();
        this.contentWarnings = parts.contentWarnings();
        this.subAgentRuns = parts.subAgentRuns();
        this.stateStore = parts.stateStore();
        this.context = parts.context();
        this.config = parts.config();
        this.providers = parts.providers();
        this.modelSwitch = parts.modelSwitch();
        this.defaultProvider = parts.defaultProvider();
        this.fastSwitch = parts.fastSwitch();
        this.maxParallel = parts.maxParallel();
        this.checkpoints = parts.checkpoints();
        this.quota = parts.quota();
        this.services = parts.services();
        this.auth = parts.auth();
        this.hooks = parts.hooks();
        this.metrics = parts.metrics();
        this.runs = parts.runs();
        service.onTurnStart(this::beginTurn);
        // a login started from the web ended: tell the chat it was started from
        commands.onLoginFinished((chatId, msg) -> service.notify(chatId, "login",
                JsonNodeFactory.instance.objectNode().put("message", msg)
                        .put("ok", msg != null && msg.startsWith("Logged in"))));
    }

    /** Starts a user turn asynchronously. @throws AgentService.RunAlreadyActiveException if the chat is busy */
    public void start(String chatId, String text) {
        // the checkpoint of the turn is opened by the run itself (beginTurn), once the run was accepted
        service.start(chatId, text);
    }

    /**
     * Runs one task to its end in a fresh chat and returns what happened. The chat belongs to {@code request.user()},
     * with that user's role (tools, permissions, unattended whitelist). Nobody can answer a question during the run: a
     * call that would ask is denied and the model goes on. The timeout cancels the run, sub-agents and scripts included.
     *
     * @throws IllegalArgumentException when the named agent is unknown
     */
    public RunResult execute(RunRequest request) {
        return runs.execute(request);
    }

    /** Opens the checkpoint of a new user turn: the first message of a run and every queued, steered or follow-up one. */
    private void beginTurn(String chatId) {
        var files = sandbox.files(chatId, null); // non-null: the files are in a container
        if (files == null) checkpoints.beginTurn(chatId, sandbox.workDir(chatId));
        else checkpoints.beginTurn(chatId, files);
    }

    /**
     * Restores the files {@code write_file} and {@code edit_file} changed in the last {@code turns} turns. Files
     * changed by shell commands are not restored. The conversation is told: the turns that made the changes stay in
     * it, and without the note the model takes the restored content for a failed write and writes it again.
     *
     * @throws AgentService.RunAlreadyActiveException if a run is in progress
     */
    public Checkpoints.UndoResult undo(String chatId, int turns) {
        if (isRunning(chatId)) throw new AgentService.RunAlreadyActiveException(chatId);
        var files = sandbox.files(chatId, null);
        Checkpoints.UndoResult result;
        try {
            result = files != null ? checkpoints.undo(chatId, files, turns)
                    : checkpoints.undo(chatId, sandbox.workDir(chatId), turns, config.externalLinks());
        } finally {
            quota.forget(chatId); // restored files change the storage size: measure it again
        }
        if (result.turns() > 0) UndoNote.append(sessions, chatId, result);
        return result;
    }

    /**
     * Stops the MCP clients and releases the sandbox (removes the web containers); a kept CLI container stays. Safe
     * to call twice.
     */
    public void close() {
        try {
            try {
                service.close();
            } finally {
                sources.close();
            }
        } finally {
            sandbox.close();
        }
    }

    /**
     * Queues a steering message for the active run, applied after the current round of tool calls; starts a run when
     * the chat is idle.
     *
     * @param agentId a running sub-agent to steer instead of the main agent (its label, e.g. {@code explore #2}, or its
     *                type when only one runs); null = the main agent
     * @throws IllegalArgumentException when {@code agentId} names no running sub-agent
     */
    public void steer(String chatId, String agentId, String text) {
        service.steer(chatId, agentId, text);
    }

    /** Queues a message applied only when the agent would otherwise finish; starts a run when the chat is idle. */
    public void followUp(String chatId, String text) {
        service.followUp(chatId, text);
    }

    /** @param kill stop a running script at once instead of letting it clean up first */
    public void cancel(String chatId, boolean kill) {
        service.cancel(chatId, kill);
    }

    /** Whether a run is in progress in the chat: on any node when the host shares a cluster. */
    public boolean isRunning(String chatId) {
        return service.isRunning(chatId);
    }

    /** The chats with a run in progress: on every node when the host shares a cluster. */
    public java.util.Set<String> runningChats() {
        return service.runningChats();
    }

    /** Sub-agents running now for the chat, oldest first. */
    public List<ActiveSubAgent> activeSubAgents(String chatId) {
        return service.activeSubAgents(chatId);
    }

    /**
     * Deletes a chat with everything kept for it: log, sub-agent runs, and (through the delete listener registered by
     * the builder) context-strategy state, grants, taint and storage accounting.
     */
    public void deleteChat(String chatId) {
        service.cancel(chatId, false);
        subAgentRuns.deleteChat(chatId);
        sessions.delete(chatId);
        try {
            service.forgetChat(chatId);
        } catch (RuntimeException e) { // boundary: the chat is gone; its run keys in the cluster expire within a day
            org.slf4j.LoggerFactory.getLogger(AgentHarness.class)
                    .info("Run state of deleted chat {} left in the cluster (it expires): {}", chatId, e.getMessage());
        }
    }

    /**
     * Removes what the shared cluster keeps of a chat that is not running (run streams, run record, dialog and
     * sub-agent copies), before the chat is deleted; nothing on the single-node cluster.
     *
     * @throws IllegalStateException when the chat is still running
     * @throws org.kendar.llm.cluster.ClusterUnavailableException when the cluster backend does not answer
     */
    public void forgetRunState(String chatId) {
        service.forgetChat(chatId);
    }

    /** Chats not updated for {@code days} days, oldest first, never {@code keepChatId}. */
    public List<ChatSessionData> staleChats(int days, String keepChatId) {
        Instant limit = Instant.now().minus(Duration.ofDays(days));
        List<ChatSessionData> out = new ArrayList<>();
        for (ChatSessionData s : sessions.list()) {
            if (!s.chatId().equals(keepChatId) && s.updatedAt().isBefore(limit)) out.add(s);
        }
        Collections.reverse(out); // list() is newest first
        return out;
    }

    /**
     * Deletes the oldest chats beyond {@code limit}, never {@code keepChatId} (which counts toward the limit).
     *
     * @return the number of deleted chats
     */
    public int enforceChatRetention(Integer limit, String keepChatId) {
        if (limit == null || limit < 1) return 0;
        List<ChatSessionData> all = sessions.list(); // newest first
        int deleted = 0;
        for (int i = all.size() - 1; i >= 0 && all.size() - deleted > limit; i--) {
            if (all.get(i).chatId().equals(keepChatId)) continue;
            deleteChat(all.get(i).chatId());
            deleted++;
        }
        return deleted;
    }

    public long lastSeq(String chatId) {
        return service.lastSeq(chatId);
    }

    /** Replays buffered events after {@code afterSeq}, then delivers live ones. @return a handle that unsubscribes */
    public Runnable subscribe(String chatId, long afterSeq, Consumer<AgentEvent> listener) {
        return service.subscribe(chatId, afterSeq, listener);
    }

    public List<ApprovalService.PendingApproval> pendingApprovals(String chatId) {
        return service.pendingApprovals(chatId);
    }

    /**
     * @param remember    allow the tool for the rest of the chat, sub-agents included
     * @param rememberDir allow file writes in the call's directory and below, for this chat
     */
    public boolean resolveApproval(String chatId, String approvalId, boolean approved, String edited,
                                   boolean remember, boolean rememberDir) {
        return service.resolveApproval(chatId, approvalId, approved, edited, remember, rememberDir);
    }

    /** Manual compaction. @throws AgentService.RunAlreadyActiveException if a run is in progress */
    public CompactResult compact(String chatId, String focus) {
        return service.compact(chatId, focus);
    }

    /** How the arguments of tool calls are checked in this chat: the {@code /validation} choice, else the config. */
    public ValidationMode toolValidation(String chatId) {
        return service.validationMode(chatId);
    }

    public void setToolValidation(String chatId, ValidationMode mode) {
        service.validationMode(chatId, mode);
    }

    /** Estimated size of the conversation of a chat, in tokens. */
    public long contextTokens(String chatId) {
        ChatSessionData s = sessions.get(chatId);
        return context.contextTokens(chatId, s.agentId(), sessions.messages(s));
    }

    /** The model providers: configured, built-in and the session entry. */
    public ProviderCatalog providers() {
        return providers;
    }

    /** The default provider of the settings last applied, or null when none is set. */
    public String defaultProvider() {
        return defaultProvider;
    }

    /** Name of the provider the main model currently comes from, or null when it was injected directly. */
    public String currentProvider() {
        return modelSwitch.name();
    }

    /** Result of {@link #switchModel}. */
    public enum SwitchStatus { SWITCHED, NEEDS_COMPACTION, REFUSED }

    public record SwitchResult(SwitchStatus status, String message) {
    }

    /**
     * Swaps the main model for new runs. When the conversation does not fit the new model context window the
     * result is {@code NEEDS_COMPACTION} (the caller asks the user), or {@code REFUSED} when compaction is not
     * available; call again with {@code compactFirst} after the user agreed.
     *
     * @throws AgentService.RunAlreadyActiveException if a run is in progress in the chat
     */
    public SwitchResult switchModel(String chatId, String providerName, boolean compactFirst) {
        if (isRunning(chatId)) throw new AgentService.RunAlreadyActiveException(chatId);
        ProviderSettings p = providers.find(providerName);
        if (p == null) return new SwitchResult(SwitchStatus.REFUSED, "Unknown provider " + providerName);
        Integer window = p.contextTokens();
        if (window != null && contextTokens(chatId) > window * 9L / 10) {
            boolean canCompact = context.kind() != ContextStrategyKind.MNEMONIC;
            if (!canCompact) {
                return new SwitchResult(SwitchStatus.REFUSED, "The conversation (~" + contextTokens(chatId)
                        + " tokens) does not fit " + providerName + " (" + window
                        + " tokens) and this context strategy cannot compact; model unchanged");
            }
            if (!compactFirst) {
                return new SwitchResult(SwitchStatus.NEEDS_COMPACTION, "The conversation (~" + contextTokens(chatId)
                        + " tokens) does not fit " + providerName + " (" + window + " tokens). Compact first?");
            }
            compact(chatId, "");
            if (contextTokens(chatId) > window * 9L / 10) {
                return new SwitchResult(SwitchStatus.REFUSED, "Still ~" + contextTokens(chatId)
                        + " tokens after compacting, more than " + providerName + " holds; model unchanged");
            }
        }
        ModelClient next = providers.client(p);
        if (maxParallel > 0) next = new LimitedModelClient(next, maxParallel);
        modelSwitch.switchTo(next, providerName, window);
        String warning = providers.stateOf(p, ownerOf(chatId)) == ProviderCatalog.UserState.NOT_CONNECTED
                ? "\nWarning: you have no credential for " + providerName + "; the next message will ask you to "
                + "connect (/login " + p.source() + ")" : "";
        return new SwitchResult(SwitchStatus.SWITCHED,
                "Model: " + providerName + " (" + p.toLlmSettings().model() + ")" + warning);
    }

    /** What {@link #reloadProviders} could not apply live. */
    public record ReloadResult(List<String> notices) {
    }

    /**
     * Replaces the providers with a new list (the administrator changed them) without a restart: the catalog, the
     * credential sources and logins of the providers with {@code userAuth}, the active model and the helper model.
     * Runs in progress keep the client they started with; the next run uses the new one. Nothing changes when the
     * list is invalid.
     * <p>
     * The active model follows the default provider while it is the default (or while there is no model at all, a
     * server started without providers): a new or changed {@code defaultProvider} becomes the active model. An active model chosen
     * apart from the default stays.
     * <p>
     * Not applied live, and reported in the result: an active provider that is no longer defined (it keeps running
     * with its old client) and a helper model that appears or disappears. The model of an agent
     * ({@code agents[].provider}) is fixed when the harness is built and also needs a restart.
     *
     * @param defaultProvider the default provider of the new settings, or null for none
     * @throws IllegalArgumentException for a duplicate provider, two marked {@code fast}, or a default provider that
     *                                  is neither in {@code list} nor a built-in
     */
    public synchronized ReloadResult reloadProviders(List<ProviderSettings> list, String defaultProvider) {
        if (defaultProvider != null && !ProviderCatalog.isBuiltIn(defaultProvider)
                && list.stream().noneMatch(p -> defaultProvider.equals(p.name()))) {
            throw new IllegalArgumentException("Unknown default provider " + defaultProvider);
        }
        List<String> notices = new java.util.ArrayList<>();
        providers.replace(list); // validates first: throws before anything else changes
        auth.oauth().reloadProviders(list);
        String before = modelSwitch.name();
        boolean followsDefault = modelSwitch.isNone() || (before != null && before.equals(this.defaultProvider));
        this.defaultProvider = defaultProvider;
        String active = followsDefault && defaultProvider != null ? defaultProvider : before;
        ProviderSettings now = active == null || ProviderCatalog.CUSTOM.equals(active) ? null : providers.find(active);
        if (active != null && !ProviderCatalog.CUSTOM.equals(active)) {
            if (list.stream().noneMatch(p -> active.equals(p.name())) && now == null) {
                notices.add("The active provider '" + active + "' is no longer defined: it keeps running with its old "
                        + "settings until another is chosen");
            } else if (now != null) {
                ModelClient next = providers.client(now);
                if (maxParallel > 0) next = new LimitedModelClient(next, maxParallel);
                modelSwitch.switchTo(next, active, now.contextTokens());
            }
        }
        ProviderSettings fast = providers.fastProvider();
        if (fastSwitch != null && fast != null) {
            fastSwitch.switchTo(providers.client(fast), fast.name(), fast.contextTokens());
        } else if ((fastSwitch == null) != (fast == null)) {
            notices.add("The helper model (the provider marked fast) was " + (fast == null ? "removed" : "added")
                    + ": restart the server to apply it");
        }
        return new ReloadResult(notices);
    }

    /** The user a chat belongs to, or null (no chat, or a chat without a user). */
    private org.kendar.llm.harness.auth.HarnessPrincipal ownerOf(String chatId) {
        return sessions().find(chatId).map(ChatSessionData::principal)
                .map(org.kendar.llm.harness.auth.HarnessPrincipal::of).orElse(null);
    }

    /**
     * What the owner of the chat has for each provider of the menus, by provider name: {@code connected},
     * {@code not connected}, {@code shared key}, or empty for a provider with only the global key.
     */
    public String providerState(String chatId, String providerName) {
        ProviderSettings p = providers.find(providerName);
        if (p == null) return "";
        return switch (providers.stateOf(p, ownerOf(chatId))) {
            case GLOBAL_KEY -> "";
            case CONNECTED -> "connected";
            case SHARED_KEY -> "shared key";
            case NOT_CONNECTED -> "not connected";
        };
    }

    /** The context strategy in use (compaction, mnemonic or a custom one). */
    public ContextStrategy contextStrategy() {
        return context;
    }

    /** Size above which the context gets compacted. */
    public long contextBudget() {
        return config.contextBudgetTokens();
    }

    /**
     * Estimated cost in USD of a chat so far: the sum of its turns, each priced with the provider that answered.
     * A lower bound when {@link ChatSessionData#unpricedTurns()} is above 0.
     */
    public double cost(ChatSessionData s) {
        return s.costUsd();
    }

    /**
     * Runs the hooks of an event the host raises outside a chat ({@link org.kendar.llm.harness.hooks.HookEvent#ROLE_CHANGED},
     * {@link org.kendar.llm.harness.hooks.HookEvent#AUDIT}); a failing hook is logged and ignored.
     *
     * @return the joined result: a denial means a hook refused the event (the audit could not be written)
     */
    public HookResult runHooks(HookContext ctx) {
        return hooks.run(ctx);
    }

    /** The instrumentation the host plugged in ({@link HarnessMetrics#noop()} by default): the host adds its own counters. */
    public HarnessMetrics metrics() {
        return metrics;
    }

    public ChatSessionService sessions() {
        return sessions;
    }

    /** Logins, OAuth sources and the token store. */
    public HarnessAuth auth() {
        return auth;
    }

    /** Services published by plugins and the host (see {@code PluginRegistrar.services()}). */
    public ServiceRegistry services() {
        return services;
    }

    /** Slash commands shared by the command line and the web front end. */
    public SlashCommands commands() {
        return commands;
    }

    public HarnessToolRegistry tools() {
        return registry;
    }

    /** The MCP servers and REST APIs: enable, disable and check them at runtime. */
    public ExternalSources sources() {
        return sources;
    }

    /** The skills: enable or disable them at runtime. */
    public SkillCatalog skills() {
        return skills;
    }

    /**
     * The files loaded at startup (settings, skills, instruction files, agent prompts, system prompt additions) in
     * which suspicious content was found; they were loaded unchanged. For the front ends to show to the user, never
     * to store with a chat. Files loaded during a chat are told by a {@code content_warning} event instead.
     */
    public List<ContentWarnings.Warning> contentWarnings() {
        return contentWarnings.all();
    }

    /** The active settings permission rules (read-only). */
    public PermissionRules permissionRules() {
        return permissionRules;
    }

    public SandboxExecutor sandbox() {
        return sandbox;
    }

    /** Working directory of a chat (root of the file tools). */
    public Path workDir(String chatId) {
        return sandbox.workDir(chatId);
    }

    /** Scratch directory of the main agent of a chat. */
    public Path scratchDir(String chatId) {
        return sandbox.scratchDir(chatId, SubAgentRunner.scratchId(sessions.get(chatId).agentId()));
    }

    /** The per-chat state documents (tool grants, todo lists). */
    public org.kendar.llm.harness.state.StateStore stateStore() {
        return stateStore;
    }

    public SubAgentRunLog subAgentRuns() {
        return subAgentRuns;
    }
}
