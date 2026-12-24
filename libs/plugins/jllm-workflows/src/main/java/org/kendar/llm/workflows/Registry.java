package org.kendar.llm.workflows;

import com.fasterxml.jackson.databind.JsonNode;
import org.kendar.llm.harness.run.RunRequest;
import org.kendar.llm.harness.run.RunResult;
import org.kendar.llm.harness.workflows.FlowToolSwitchService;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Java actions, Java choosers and the model gateway, all looked up by registered name only. */
public final class Registry {

    /**
     * What an action sees: the whole context, plus run and step identity for idempotence.
     *
     * @param params the step's {@code with} object, its text values rendered; an empty object when the step has none
     */
    public record ActionCall(String runId, String stepId, FlowContext context, JsonNode taskResult, JsonNode params,
                             Asker asker) {
        /** Asks a person; returns the recorded answer at once, or pauses the run and runs the action again later. */
        public JsonNode ask(Question q) {
            return asker.ask(q);
        }

        public String askText(String key, String text) {
            return ask(Question.text(key, text)).asText();
        }

        public String askSingle(String key, String text, java.util.List<Question.Option> options) {
            return ask(Question.single(key, text, options)).asText();
        }

        public JsonNode askMulti(String key, String text, java.util.List<Question.Option> options, int min, int max) {
            return ask(Question.multi(key, text, options, min, max));
        }

        /** Stable key for side effects: the same after a crash and resume. */
        public String idempotencyKey() {
            return runId + "/" + stepId;
        }
    }

    /** Engine side of {@link ActionCall#ask}. */
    @FunctionalInterface
    public interface Asker {
        JsonNode ask(Question q);
    }

    @FunctionalInterface
    public interface FlowAction {
        /** Returns the step result; throwing an exception raises a flow error. */
        JsonNode run(ActionCall call) throws Exception;
    }

    @FunctionalInterface
    public interface Chooser {
        /** Must return one of the declared outcomes. */
        String choose(ActionCall call) throws Exception;
    }

    /** A chooser's outcome and why it was chosen; the engine journals the detail with the decision. */
    public record Choice(String outcome, JsonNode detail) {
    }

    /** A chooser that also explains its choice. */
    public interface ExplainingChooser extends Chooser {
        Choice explain(ActionCall call) throws Exception;

        @Override
        default String choose(ActionCall call) throws Exception {
            return explain(call).outcome();
        }
    }

    /** The host's agent loop, seen as a function: one task in, what happened out. */
    @FunctionalInterface
    public interface ModelGateway {
        /** @throws org.kendar.llm.harness.auth.LoginRequiredException when the run's user has no credential */
        RunResult execute(RunRequest request) throws Exception;
    }

    /** A short answer to a closed question from a cheap model. */
    @FunctionalInterface
    public interface Classifier {
        String classify(String principal, String system, String user) throws Exception;
    }

    private final Map<String, FlowAction> actions = new ConcurrentHashMap<>();
    private final Map<String, Chooser> choosers = new ConcurrentHashMap<>();
    private final Map<String, java.util.Set<String>> actionRoles = new ConcurrentHashMap<>();
    private volatile ModelGateway model;
    private volatile Classifier classifier;
    private volatile FlowToolSwitchService switches = FlowToolSwitchService.NONE;
    private volatile java.util.function.Supplier<Map<String, String>> settings = Map::of;
    private volatile java.util.function.Supplier<java.time.Duration> taskTimeout = () -> DEFAULT_TASK_TIMEOUT;

    /** Wall-clock limit of a model task of a flow that sets none itself. */
    public static final java.time.Duration DEFAULT_TASK_TIMEOUT = java.time.Duration.ofMinutes(15);

    /** The limit of a model task when neither the task nor its flow names one (a plugin setting), asked for each task. */
    public Registry taskTimeout(java.util.function.Supplier<java.time.Duration> d) {
        this.taskTimeout = d;
        return this;
    }

    /** @throws IllegalArgumentException when the limit is not positive */
    public java.time.Duration taskTimeout() {
        java.time.Duration d = taskTimeout.get();
        if (d == null || d.isZero() || d.isNegative()) throw new IllegalArgumentException("The task timeout must be positive");
        return d;
    }

    /** The host settings a run pins when it starts (model and similar), looked up when a run is made or resumed. */
    public Registry settings(java.util.function.Supplier<Map<String, String>> s) {
        this.settings = s;
        return this;
    }

    public Map<String, String> settings() {
        return settings.get();
    }

    private volatile java.util.function.Predicate<String> commandUsers = u -> false;

    /**
     * Who may run shell commands on the server (the {@code run-command} action, checklist checks and commit): the
     * predicate gets the user. Nobody by default; {@link Workflows} installs administrators plus the configured roles.
     */
    public Registry commandUsers(java.util.function.Predicate<String> p) {
        this.commandUsers = p == null ? u -> false : p;
        return this;
    }

    /** Whether the user may run shell commands. */
    public boolean mayRunCommands(String user) {
        return user != null && commandUsers.test(user);
    }

    /** @throws FlowException (PERMISSION) when the user may not run shell commands */
    public void requireCommands(String user) {
        if (!mayRunCommands(user)) throw new FlowException(FlowException.Kind.PERMISSION, COMMANDS_DENIED);
    }

    public static final String COMMANDS_DENIED = "Running shell commands (run-command, checklist checks and commit) is "
            + "allowed only to administrators and to roles an administrator granted it";

    /** Limits an action to the given roles; an action never restricted is allowed for everyone. */
    public Registry restrict(String action, String... roles) {
        actionRoles.put(action, java.util.Set.of(roles));
        return this;
    }

    /** @return the roles allowed to use the action, or empty when it is allowed for all */
    public java.util.Set<String> rolesOf(String action) {
        return actionRoles.getOrDefault(action, java.util.Set.of());
    }

    private final java.util.Set<String> askingActions = ConcurrentHashMap.newKeySet();
    private final java.util.Set<String> askingChoosers = ConcurrentHashMap.newKeySet();

    /** Declares that the action may ask people questions, so it cannot be used in an unattended flow. */
    public Registry asking(String action) {
        askingActions.add(action);
        return this;
    }

    /** Declares that the chooser may ask people questions. */
    public Registry askingChooser(String chooser) {
        askingChoosers.add(chooser);
        return this;
    }

    /** Names of the registered actions, sorted. */
    public java.util.List<String> actionNames() {
        return actions.keySet().stream().sorted().toList();
    }

    /** Names of the registered choosers, sorted. */
    public java.util.List<String> chooserNames() {
        return choosers.keySet().stream().sorted().toList();
    }

    public boolean asks(String action) {
        return askingActions.contains(action);
    }

    public boolean chooserAsks(String chooser) {
        return askingChoosers.contains(chooser);
    }

    public Registry action(String name, FlowAction a) {
        if (actions.putIfAbsent(name, a) != null) throw new IllegalStateException("Duplicate action " + name);
        return this;
    }

    public Registry chooser(String name, Chooser c) {
        if (choosers.putIfAbsent(name, c) != null) throw new IllegalStateException("Duplicate chooser " + name);
        return this;
    }

    public Registry model(ModelGateway m) {
        this.model = m;
        return this;
    }

    public FlowAction action(String name) {
        return actions.get(name);
    }

    public Chooser chooser(String name) {
        return choosers.get(name);
    }

    public ModelGateway model() {
        return model;
    }

    /** Where the tools users switched off per flow are kept; by default nothing is ever off. */
    public Registry switches(FlowToolSwitchService s) {
        this.switches = s == null ? FlowToolSwitchService.NONE : s;
        return this;
    }

    public FlowToolSwitchService switches() {
        return switches;
    }

    public Registry classifier(Classifier c) {
        this.classifier = c;
        return this;
    }

    public Classifier classifier() {
        return classifier;
    }
}
