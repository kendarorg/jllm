package org.kendar.llm.harness.agent;

import org.kendar.llm.harness.auth.UserPolicy;
import org.kendar.llm.harness.run.ToolLimit;
import org.kendar.llm.harness.skills.SkillTool;
import org.kendar.llm.harness.tools.HarnessTool;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** The tools offered to the model of a chat: the fixed ones, the chat's groups, and the user's own filter. */
final class ToolOffer {
    private final AgentLoop.Deps deps;
    /** The opt-in tool that lets the model ask for more turns; offered to the users whose effective limits enable it. */
    private final HarnessTool turnExtension;

    /** The flow's narrowing of the run now going on in a chat (see {@link #limited}); absent = none. */
    private final Map<String, ToolLimit> runLimits = new ConcurrentHashMap<>();

    ToolOffer(AgentLoop.Deps deps) {
        this.deps = deps;
        this.turnExtension = new TurnExtensionTool(deps.config().maxTurns());
    }

    /**
     * Runs {@code work} with the run's tool limit in force for the chat: the tools are offered and dispatched through
     * the user's policy and, on top of it, through {@code limit} (sub-agents and script calls included, they run in the
     * same chat). The previous limit of the chat is restored afterwards.
     */
    <T> T limited(String chatId, ToolLimit limit, java.util.function.Supplier<T> work) {
        if (limit == null) return work.get();
        ToolLimit before = runLimits.put(chatId, limit);
        try {
            return work.get();
        } finally {
            if (before == null) runLimits.remove(chatId);
            else runLimits.put(chatId, before);
        }
    }

    /** Whether the run now going on in the chat may use the tool: true when no run limit is in force. */
    boolean runAllows(String chatId, String toolName) {
        ToolLimit l = runLimits.get(chatId);
        return l == null || l.allows(toolName);
    }

    /**
     * Tools offered to the chat whatever the tool groups: the context strategy's and the harness's, and
     * {@code request_more_turns} when the effective limits of the chat's user enable it (read now, so a change of the
     * global setting applies to the next run).
     */
    List<HarnessTool> fixedTools(String chatId) {
        List<HarnessTool> ctx = deps.context().tools();
        boolean ext = deps.limitsOf(chatId).turnExtensionEnabled();
        if (deps.harnessTools().isEmpty() && !ext) return ctx;
        List<HarnessTool> all = new ArrayList<>(ctx);
        all.addAll(deps.harnessTools());
        if (ext) all.add(turnExtension);
        return all;
    }

    /**
     * The tool set is chosen once, on the chat's first message, and stored; it only grows, through
     * request_tool_group or a user message naming a tool it lacks. Keeping it stable keeps the prompt prefix (and the
     * model's KV cache) intact.
     */
    List<HarnessTool> chatTools(String chatId, String userText) {
        var sessions = deps.sessions();
        var registry = deps.registry();
        var toolSelector = deps.toolSelector();
        if (!sessions.hasToolGroups(chatId)) {
            sessions.setToolGroups(chatId, toolSelector.selectGroups(chatId, userText, registry.all()));
        } else if (userText != null && !userText.isBlank()) {
            Set<String> named = ToolSelector.namedGroups(userText, registry.all(), sessions.toolGroups(chatId));
            if (!named.isEmpty()) sessions.addToolGroups(chatId, named);
        }
        List<HarnessTool> tools = new ArrayList<>(toolSelector.forGroups(sessions.toolGroups(chatId), registry.all()));
        tools.addAll(fixedTools(chatId));
        if (deps.requestToolGroup() != null && deps.requestToolGroup().offered(chatId)) {
            tools.add(deps.requestToolGroup());
        }
        tools.add(deps.subAgentTool());
        // the user's tool filter: applied to every tool offered to the model, including the ones added above
        UserPolicy policy = deps.identity().policyOf(chatId);
        tools.removeIf(t -> !policy.allows(t));
        // the chat's own tool set (tools switched off for this chat only)
        tools.removeIf(t -> !sessions.chatAllowsTool(chatId, t.name()));
        tools.removeIf(t -> !runAllows(chatId, t.name()));
        chatSkills(chatId, tools, policy);
        return tools;
    }

    /**
     * Restricts the skill tool to the skills of the chat's own set and of the user's policy, adds the user's own
     * skills; drops it when none is left.
     */
    void chatSkills(String chatId, List<HarnessTool> tools, UserPolicy policy) {
        var sessions = deps.sessions();
        for (int i = tools.size() - 1; i >= 0; i--) {
            if (tools.get(i) instanceof SkillTool st) {
                var view = st.forChat(skill -> policy.keepsSkill(skill) && sessions.chatAllowsSkill(chatId, skill),
                        policy.skills());
                if (view.offered().isEmpty() && (st.catalogEmpty() || !st.offered().isEmpty())) tools.remove(i);
                else tools.set(i, view);
            }
        }
    }
}
