package org.kendar.llm.workflows;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import java.time.Duration;
import java.util.List;
import org.kendar.llm.harness.plugin.HarnessPlugin;
import org.kendar.llm.harness.plugin.PluginDescriptor;
import org.kendar.llm.harness.plugin.PluginRegistrar;
import org.kendar.llm.harness.plugin.PluginStorages;
import org.kendar.llm.harness.plugin.SettingField;
import org.kendar.llm.harness.run.AgentRuns;
import org.kendar.llm.harness.workflows.WorkflowApi;

import java.util.HashSet;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Deterministic flows. Contributes slash commands and publishes the {@link WorkflowApi} service; flows are never
 * exposed to the model as tools. When the plugin is absent or disabled none of this exists.
 *
 * <p>Settings: {@code adminRole}
 * (default {@code admin}), {@code chatUser} (the user chat commands act as; default {@code local}) and
 * {@code chatRoles}, {@code commandRoles} (roles whose flows may run shell commands, when the host does not decide it)
 * and {@code taskTimeoutSeconds} (wall-clock limit of a model task whose task and flow name none; default 900, must be
 * positive). A change applies from the next call. Flows, tasks and runs go to the {@link PluginStorages} the host must publish, so they
 * follow its store (files or SQL). The model comes from the host's {@link AgentRuns} service when it publishes one.
 */
public final class WorkflowsPlugin implements HarnessPlugin {

    public static final String ID = "jllm-workflows";

    @Override
    public String id() {
        return ID;
    }

    @Override
    public PluginDescriptor describe() {
        Settings d = Settings.from(null);
        return new PluginDescriptor("Runs flows: fixed steps of model tasks, commands and questions to the user, started "
                + "with /flow-start.", List.of(
                SettingField.of("adminRole", SettingField.Type.STRING, "Administrator role")
                        .withHelp("Users with this role edit the global flows and tasks")
                        .withDefault(d.adminRole()),
                SettingField.of("chatUser", SettingField.Type.STRING, "User of the chat commands")
                        .withHelp("The user the /flow commands act as")
                        .withDefault(d.chatUser()),
                SettingField.of("chatRoles", SettingField.Type.STRING_LIST, "Roles of the chat commands")
                        .withHelp("The roles the /flow commands act with")
                        .withDefault(d.chatRoles()),
                SettingField.of("commandRoles", SettingField.Type.STRING_LIST, "Roles that may run commands")
                        .withHelp("Roles whose flows may run shell commands. Not used when the host decides it with its own roles")
                        .withDefault(d.commandRoles()),
                SettingField.of("taskTimeoutSeconds", SettingField.Type.NUMBER, "Task timeout (seconds)")
                        .withHelp("Time limit of a model task when neither the task nor the flow sets one; above 0")
                        .withDefault(Registry.DEFAULT_TASK_TIMEOUT.toSeconds()).withRange(0, null)),
                null, null);
    }

    @Override
    public void validateSettings(JsonNode settings) {
        Settings.from(settings);
    }

    /** {@code plugins.jllm-workflows.settings}. */
    record Settings(String adminRole, String chatUser, Set<String> chatRoles, Set<String> commandRoles,
                    Duration taskTimeout) {

        /** @throws IllegalArgumentException naming the key, for a value that cannot be used */
        static Settings from(JsonNode n) {
            JsonNode s = n == null ? MissingNode.getInstance() : n;
            double timeout = s.path("taskTimeoutSeconds").asDouble(Registry.DEFAULT_TASK_TIMEOUT.toSeconds());
            if (!(timeout > 0)) throw new IllegalArgumentException("taskTimeoutSeconds must be positive");
            return new Settings(s.path("adminRole").asText("admin"), s.path("chatUser").asText("local"),
                    texts(s.path("chatRoles")), texts(s.path("commandRoles")),
                    Duration.ofMillis(Math.max(1, Math.round(timeout * 1000))));
        }

        private static Set<String> texts(JsonNode list) {
            Set<String> out = new HashSet<>();
            list.forEach(e -> out.add(e.asText()));
            return out;
        }
    }

    @Override
    public void install(PluginRegistrar registrar, JsonNode settings) {
        Settings.from(settings); // a bad value stops the start
        // asked at each use: an administrator changes them while the application runs
        Supplier<Settings> now = () -> Settings.from(registrar.pluginSettings().effective((String) null));

        Registry registry = ActionProvider.load(WorkflowsPlugin.class.getClassLoader());
        var services = registrar.services();
        registry.taskTimeout(() -> now.get().taskTimeout());
        registry.model(r -> execute(runs(services), r));
        registry.settings(() -> services.lookup(AgentRuns.class).map(AgentRuns::settings).orElse(java.util.Map.of()));
        registry.classifier((principal, sys, question) -> runs(services).classify(principal, sys, question));
        var storage = services.lookup(PluginStorages.class).orElseThrow(() -> new IllegalStateException(
                "Plugin '" + ID + "' keeps its flows in the plugin storage of the host, and this host publishes none"))
                .forPlugin(ID);
        RunStore runs = new PluginStores.Runs(storage);
        FlowStore flows = new PluginStores.Flows(storage);
        TaskStore tasks = new PluginStores.Tasks(storage);
        // the web host keeps what users switched off per flow in the user profile; otherwise beside the flows
        registry.switches(services.lookup(org.kendar.llm.harness.workflows.FlowToolSwitchService.class)
                .orElseGet(() -> new PluginStores.Switches(storage)));
        // who may run shell commands: the host's editable roles when it publishes them, else the plugin setting
        java.util.function.Predicate<Set<String>> commandRoles = services
                .lookup(org.kendar.llm.harness.workflows.CommandRoles.class)
                .<java.util.function.Predicate<Set<String>>>map(c -> c::allowed)
                .orElse(rs -> rs.stream().anyMatch(now.get().commandRoles()::contains));
        WorkflowApiImpl api = WorkflowApiImpl.create(registry, runs, flows, tasks, () -> now.get().adminRole(),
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

        FlowCommands c = new FlowCommands(api, now);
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
