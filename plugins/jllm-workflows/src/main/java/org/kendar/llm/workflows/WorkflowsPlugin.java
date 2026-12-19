package org.kendar.llm.workflows;

import com.fasterxml.jackson.databind.JsonNode;
import org.kendar.llm.harness.plugin.HarnessPlugin;
import org.kendar.llm.harness.plugin.PluginRegistrar;
import org.kendar.llm.harness.plugin.PluginStorages;
import org.kendar.llm.harness.run.AgentRuns;
import org.kendar.llm.harness.workflows.WorkflowApi;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

/**
 * Deterministic flows. Contributes slash commands and publishes the {@link WorkflowApi} service; flows are never
 * exposed to the model as tools. When the plugin is absent or disabled none of this exists.
 *
 * <p>Settings: {@code dir} (where flows and runs are kept; default {@code ~/.jllm-workflows}), {@code adminRole}
 * (default {@code admin}), {@code chatUser} (the user chat commands act as; default {@code local}) and
 * {@code chatRoles} and {@code taskTimeoutSeconds} (wall-clock limit of a model task whose task and flow name none;
 * default 900, must be positive). Flows and runs go to the host's {@link PluginStorages} when it publishes one. The model comes from the host's {@link AgentRuns} service when it publishes one.
 */
public final class WorkflowsPlugin implements HarnessPlugin {

    public static final String ID = "jllm-workflows";

    @Override
    public String id() {
        return ID;
    }

    @Override
    public void install(PluginRegistrar registrar, JsonNode settings) {
        Path dir = Path.of(settings.path("dir").asText(System.getProperty("user.home") + "/.jllm-workflows"));
        String admin = settings.path("adminRole").asText("admin");
        String user = settings.path("chatUser").asText("local");
        Set<String> roles = new HashSet<>();
        settings.path("chatRoles").forEach(n -> roles.add(n.asText()));

        Registry registry = ActionProvider.load(WorkflowsPlugin.class.getClassLoader());
        var services = registrar.services();
        double timeout = settings.path("taskTimeoutSeconds").asDouble(Registry.DEFAULT_TASK_TIMEOUT.toSeconds());
        if (!(timeout > 0)) throw new IllegalArgumentException("taskTimeoutSeconds must be positive");
        registry.taskTimeout(java.time.Duration.ofMillis(Math.max(1, Math.round(timeout * 1000))));
        registry.model(r -> execute(runs(services), r));
        registry.settings(() -> services.lookup(AgentRuns.class).map(AgentRuns::settings).orElse(java.util.Map.of()));
        registry.classifier((principal, sys, question) -> runs(services).classify(principal, sys, question));
        // the web application publishes its plugin storage; without it flows live in files
        var storage = services.lookup(PluginStorages.class).map(s -> s.forPlugin(ID));
        RunStore runs = storage.<RunStore>map(PluginStores.Runs::new).orElseGet(() -> new RunStore.Files(dir.resolve("runs")));
        FlowStore flows = storage.<FlowStore>map(PluginStores.Flows::new).orElseGet(() -> new FlowStore.Files(dir.resolve("flows")));
        TaskStore tasks = storage.<TaskStore>map(PluginStores.Tasks::new).orElseGet(() -> new TaskStore.Files(dir.resolve("tasks")));
        // the web host keeps what users switched off per flow in the user profile; otherwise in files beside the flows
        registry.switches(services.lookup(org.kendar.llm.harness.workflows.FlowToolSwitchService.class)
                .orElseGet(() -> new FileFlowToolSwitches(dir.resolve("tool-switches"))));
        // who may run shell commands: the host's editable roles when it publishes them, else the plugin setting
        Set<String> commandRoleSetting = new HashSet<>();
        settings.path("commandRoles").forEach(n -> commandRoleSetting.add(n.asText()));
        java.util.function.Predicate<Set<String>> commandRoles = services
                .lookup(org.kendar.llm.harness.workflows.CommandRoles.class)
                .<java.util.function.Predicate<Set<String>>>map(c -> c::allowed)
                .orElse(rs -> rs.stream().anyMatch(commandRoleSetting::contains));
        WorkflowApiImpl api = WorkflowApiImpl.create(registry, runs, flows, tasks, admin,
                services.lookup(org.kendar.llm.harness.workflows.UnattendedRoles.class)
                        .<java.util.function.Predicate<Set<String>>>map(u -> u::allowed).orElse(null),
                commandRoles,
                () -> services.lookup(org.kendar.llm.harness.workflows.RunStartGate.class).orElse(null));
        // runs record the node that walks them, so a restarted or surviving node knows which runs to continue
        api.workflows().nodes(new ClusterRunNodes(services));
        services.publish(WorkflowApi.class, api);
        // a deleted or expired user: their runs are cancelled and removed, so a run never outlives its owner
        services.lookup(org.kendar.llm.harness.identity.UserLifecycle.class)
                .ifPresent(l -> l.register("flow-runs", api.workflows()::dropUser));

        FlowCommands c = new FlowCommands(api, user, roles);
        registrar.command("/flows", "List the flows you can start", c::list);
        registrar.command("/flow-start", "Start a flow: /flow-start [--chat] NAME [JSON input]", c::start);
        registrar.command("/flow-resume", "Answer a waiting run: /flow-resume RUN ANSWER", c::resume);
        registrar.command("/flow-request", "Send a request to a run: /flow-request RUN KIND [JSON]", c::request);
        registrar.command("/flow-cancel", "Cancel a run: /flow-cancel RUN", c::cancel);
    }

    /**
     * A task runs the agent loop only when it sets a non-empty {@code tools} or its agent itself lists tools; any other
     * task (no {@code tools}, agent without tools such as {@code general}; or {@code []}) is one plain completion.
     */
    static org.kendar.llm.harness.run.RunResult execute(AgentRuns runs, org.kendar.llm.harness.run.RunRequest r) {
        if (r.tools() == null && !runs.agentListsTools(r.agent())) {
            r = new org.kendar.llm.harness.run.RunRequest(r.user(), r.agent(), r.system(), r.prompt(), java.util.List.of(),
                    r.approved(), r.approvals(), r.title(), r.maxTurns(), r.timeout(), r.toolLimit());
        }
        return runs.execute(r);
    }

    private static AgentRuns runs(org.kendar.llm.harness.plugin.ServiceRegistry services) {
        return services.lookup(AgentRuns.class)
                .orElseThrow(() -> new IllegalStateException("The host offers no model for flows"));
    }
}
