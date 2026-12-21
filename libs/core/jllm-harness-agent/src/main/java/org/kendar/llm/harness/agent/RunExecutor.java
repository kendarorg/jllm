package org.kendar.llm.harness.agent;

import org.kendar.llm.harness.auth.CallerScope;
import org.kendar.llm.harness.auth.HarnessPrincipal;
import org.kendar.llm.harness.llm.ModelClient;
import org.kendar.llm.harness.llm.ModelSwitch;
import org.kendar.llm.harness.llm.Usage;
import org.kendar.llm.harness.run.AgentRuns;
import org.kendar.llm.harness.run.RunRequest;
import org.kendar.llm.harness.run.RunResult;
import org.kendar.llm.harness.run.RunStatus;
import org.kendar.llm.harness.session.ChatSessionService;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * The synchronous run: a chat, one agent task in it, the result. See {@link RunRequest}. A run with an explicit empty
 * tool list is one plain completion with the agent's model and prompt; every other run is the agent loop.
 */
public final class RunExecutor implements AgentRuns {
    private static final int TITLE_MAX = 60;
    private static final int MAX_TOKENS = 4096;

    private final AgentCatalog agents;
    private final ChatSessionService sessions;
    private final Supplier<SubAgentRunner> runner;
    private final ModelClient model;
    private final ModelClient fast;
    /** The chat of each titled run, by user and title: runs with the same title share it. */
    private final Map<String, String> chats = new ConcurrentHashMap<>();

    /** @param fast the cheap model of the host; null = the main model */
    public RunExecutor(AgentCatalog agents, ChatSessionService sessions, Supplier<SubAgentRunner> runner,
                       ModelClient model, ModelClient fast) {
        this.agents = agents;
        this.sessions = sessions;
        this.runner = runner;
        this.model = model;
        this.fast = fast == null ? model : fast;
    }

    /**
     * Runs the agent in a chat of the request's user and waits.
     *
     * @throws IllegalArgumentException when the named agent is unknown
     */
    @Override
    public RunResult execute(RunRequest request) {
        String name = request.agent() == null ? AgentCatalog.DEFAULT : request.agent();
        AgentDefinition def = agents.get(name);
        if (def == null) throw new IllegalArgumentException("Unknown agent '" + name + "'");
        List<String> tools = request.tools();
        if (tools != null && tools.isEmpty()) return plain(request, def);
        if (tools != null) { // the request chooses the tools; the user's role still limits them in the loop
            def = new AgentDefinition(def.name(), def.description(), tools.contains("*") ? List.of() : tools,
                    def.prompt(), def.inheritContext(), def.model(), def.readOnly(), def.temperature(), def.thinking());
        }
        return runner.get().execute(chat(request), request, def);
    }

    @Override
    public boolean agentListsTools(String agent) {
        String name = agent == null ? AgentCatalog.DEFAULT : agent;
        AgentDefinition def = agents.get(name);
        if (def == null) throw new IllegalArgumentException("Unknown agent '" + name + "'");
        return !def.tools().isEmpty();
    }

    @Override
    public String classify(String principal, String system, String user) {
        return CallerScope.call(scopeOf(principal), () -> fast.simpleComplete(null, system, user, 16, 0.0, null));
    }

    @Override
    public Map<String, String> settings() {
        Map<String, String> m = new TreeMap<>();
        if (model instanceof ModelSwitch sw) {
            if (sw.name() != null) m.put("model", sw.name());
            if (sw.contextTokens() != null) m.put("contextTokens", String.valueOf(sw.contextTokens()));
        }
        return m;
    }

    /** One completion, no tools: the agent's model, prompt and temperature, the user's credential. */
    private RunResult plain(RunRequest request, AgentDefinition def) {
        ModelClient client = def.model() != null ? def.model() : model;
        String agentPrompt = def.prompt() == null ? "" : def.prompt();
        String system = request.system() == null ? agentPrompt
                : agentPrompt.isBlank() ? request.system() : agentPrompt + "\n\n" + request.system();
        AtomicReference<Usage> used = new AtomicReference<>(Usage.ZERO);
        var worker = Executors.newVirtualThreadPerTaskExecutor();
        try {
            Future<String> f = worker.submit(CallerScope.wrapCallable(() -> CallerScope.call(scopeOf(request.user()),
                    () -> client.simpleComplete(null, system, request.prompt(), MAX_TOKENS, def.temperature(),
                            u -> used.accumulateAndGet(u, Usage::plus)))));
            try {
                return new RunResult(f.get(request.timeout().toNanos(), TimeUnit.NANOSECONDS), RunStatus.OK, used.get(),
                        1, List.of());
            } catch (TimeoutException e) {
                f.cancel(true);
                return new RunResult("", RunStatus.TIMEOUT, used.get(), 1, List.of());
            } catch (ExecutionException e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                if (cause instanceof org.kendar.llm.harness.auth.LoginRequiredException login) throw login;
                return new RunResult(String.valueOf(cause.getMessage()), RunStatus.ERROR, used.get(), 1, List.of());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                f.cancel(true);
                return new RunResult("", RunStatus.ERROR, used.get(), 1, List.of());
            }
        } finally {
            worker.shutdownNow();
        }
    }

    private static HarnessPrincipal scopeOf(String principal) {
        return principal == null || principal.isBlank() ? null : HarnessPrincipal.of(principal);
    }

    /** The chat of the run: shared by the runs of one user and title, otherwise a new one named after the prompt. */
    private String chat(RunRequest request) {
        if (request.title() != null) {
            return chats.computeIfAbsent((request.user() == null ? "" : request.user()) + "\u0000" + request.title(),
                    k -> sessions.create(request.title(), request.user()).chatId());
        }
        String one = request.prompt().replaceAll("\s+", " ").strip();
        String title = "run: " + (one.length() > TITLE_MAX ? one.substring(0, TITLE_MAX - 1) + "…" : one);
        return sessions.create(title, request.user()).chatId();
    }
}
