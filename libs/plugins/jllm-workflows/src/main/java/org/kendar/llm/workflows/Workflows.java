package org.kendar.llm.workflows;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.kendar.llm.harness.auth.FlowToolSwitches;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * The API front ends use (command line, chat, web): flow ownership and start, list, answer, request, cancel with
 * user isolation. Personal flows are seen only by their owner, global flows by everybody their {@code roles} allow,
 * and a run only by the user who started it. A global flow runs as the starting user.
 */
public final class Workflows {
    /**
     * One line of a flow listing.
     *
     * @param roles      the roles a global flow is shared with (empty: everybody)
     * @param canEdit    whether the user may change or delete it
     * @param sharedWithYou false when an administrator sees a global flow only because administrators see everything
     */
    public record Entry(String scope, String name, List<String> roles, boolean canEdit, boolean sharedWithYou) {
    }

    private final FlowEngine engine;
    private final FlowStore flows;
    private final TaskStore tasks;
    private final Registry registry;
    private final Function<String, Set<String>> rolesOf;
    private final java.util.function.Supplier<String> adminRole;
    private final java.util.function.Predicate<Set<String>> mayRunUnattended;
    private final java.util.function.Predicate<Set<String>> commandRoles;
    private final FlowLibrary library = new StoreLibrary();

    /**
     * @param rolesOf   the roles of a user, from the host
     * @param adminRole the role that may manage global flows, asked at each call
     * @param mayRunUnattended whether a user holding these roles may own an unattended flow (administrators always
     *                  may); null: every user may (single user)
     */
    public Workflows(Registry registry, RunStore runs, FlowStore flows, TaskStore tasks,
                     Function<String, Set<String>> rolesOf,
                     java.util.function.Supplier<String> adminRole, java.util.function.Predicate<Set<String>> mayRunUnattended) {
        this(registry, runs, flows, tasks, rolesOf, adminRole, mayRunUnattended, null);
    }

    /**
     * @param commandRoles whether a user holding these roles may run shell commands (run-command, checklist checks);
     *                  administrators always may; null: administrators only
     */
    public Workflows(Registry registry, RunStore runs, FlowStore flows, TaskStore tasks,
                     Function<String, Set<String>> rolesOf,
                     java.util.function.Supplier<String> adminRole, java.util.function.Predicate<Set<String>> mayRunUnattended,
                     java.util.function.Predicate<Set<String>> commandRoles) {
        this.mayRunUnattended = mayRunUnattended;
        this.commandRoles = commandRoles;
        this.registry = registry;
        this.flows = flows;
        this.tasks = tasks;
        this.rolesOf = rolesOf;
        this.adminRole = adminRole;
        this.engine = new FlowEngine(registry, runs, library).rolesOf(rolesOf);
        registry.commandUsers(this::mayRunCommands);
    }

    /** Whether the user may run shell commands: an administrator, or a role an administrator granted it. */
    public boolean mayRunCommands(String user) {
        return isAdmin(user) || (commandRoles != null && commandRoles.test(rolesOf.apply(user)));
    }

    /** Whether the flow runs shell commands: a run-command step, a checklist with checks, or a commit command. */
    static boolean usesCommands(JsonNode n) {
        if (n == null) return false;
        if (n.isObject()) {
            String type = n.path("type").asText();
            if ("action".equals(type) && BuiltinActions.RUN_COMMAND.equals(n.path("action").asText())) return true;
            if ("checklist".equals(type) && (n.path("commit").path("enabled").asBoolean(false) || hasChecks(n))) return true;
        }
        for (JsonNode c : n) if (usesCommands(c)) return true;
        return false;
    }

    /** A non-empty {@code checks} list anywhere under the checklist step (its own or an item's). */
    private static boolean hasChecks(JsonNode n) {
        if (n.path("checks").isArray() && !n.get("checks").isEmpty()) return true;
        for (JsonNode c : n) if (hasChecks(c)) return true;
        return false;
    }

    /** Library over the store; applies scope separation and role restrictions. */
    private final class StoreLibrary implements FlowLibrary {
        @Override
        public Optional<FlowDef> find(String scope, String name, String user) {
            return GLOBAL.equals(scope) ? flows.get(GLOBAL, null, name).filter(f -> mayRun(f, user))
                    : flows.get(PERSONAL, user, name);
        }
    }

    /** Whether the user may own a flow marked {@code "unattended": true}: an administrator, or a role with the flag. */
    public boolean mayOwnUnattended(String user) {
        return mayRunUnattended == null || isAdmin(user) || mayRunUnattended.test(rolesOf.apply(user));
    }

    private static boolean unattended(FlowDef f) {
        return f.doc().path("unattended").asBoolean(false);
    }

    private static final String UNATTENDED_DENIED = "Only administrators and users whose role allows unattended runs may "
            + "own an unattended flow";

    public boolean isAdmin(String user) {
        return rolesOf.apply(user).contains(adminRole.get());
    }

    /** Administrators see every global flow, whatever its roles. */
    private boolean mayRun(FlowDef f, String user) {
        return isAdmin(user) || sharedWith(f, user);
    }

    /** A global flow without {@code roles} is for everybody. */
    private boolean sharedWith(FlowDef f, String user) {
        JsonNode r = f.doc().path("roles");
        if (!r.isArray() || r.isEmpty()) return true;
        Set<String> mine = rolesOf.apply(user);
        for (JsonNode n : r) if (mine.contains(n.asText())) return true;
        return false;
    }

    private static List<String> rolesField(FlowDef f) {
        List<String> out = new ArrayList<>();
        if (f.doc().path("roles").isArray()) f.doc().path("roles").forEach(n -> out.add(n.asText()));
        return out;
    }

    public List<Entry> list(String user) {
        boolean admin = isAdmin(user);
        List<Entry> out = new ArrayList<>();
        for (FlowDef f : flows.listGlobal()) {
            if (mayRun(f, user)) out.add(new Entry(FlowLibrary.GLOBAL, f.name(), rolesField(f), admin, sharedWith(f, user)));
        }
        for (FlowDef f : flows.listPersonal(user)) out.add(new Entry(FlowLibrary.PERSONAL, f.name(), List.of(), true, true));
        return out;
    }

    /** When the name exists in both scopes the caller must say which one. */
    public FlowDef resolve(String user, String name, String scope) {
        if (scope != null) {
            return library.find(scope, name, user).orElseThrow(() -> new FlowException(
                    FlowException.Kind.PERMISSION, "Flow '" + name + "' (" + scope + ") does not exist or is not allowed"));
        }
        Optional<FlowDef> g = library.find(FlowLibrary.GLOBAL, name, user);
        Optional<FlowDef> p = library.find(FlowLibrary.PERSONAL, name, user);
        if (g.isPresent() && p.isPresent()) {
            throw new FlowException(FlowException.Kind.INVALID_FLOW,
                    "Flow '" + name + "' exists as global and personal; state the scope");
        }
        return g.or(() -> p).orElseThrow(() -> new FlowException(FlowException.Kind.PERMISSION,
                "Flow '" + name + "' does not exist or is not allowed"));
    }

    private static final String ONLY_ADMIN_LIMIT = "Only administrators set, change or remove the tool limit "
            + "(allowedTools) of a flow or task";

    /**
     * Whether the save would change the {@code allowedTools} stored for the flow or task: added, changed or removed.
     * Only an administrator may; everybody else must send the stored list back unchanged.
     */
    private static boolean limitChanged(java.util.List<String> stored, java.util.List<String> given) {
        return !java.util.Objects.equals(stored, given);
    }

    private java.util.List<String> storedLimit(String scope, String user, String name) {
        return flows.get(scope, user, name).map(FlowDef::allowedTools).orElse(null);
    }

    /** Saves a flow in place after the save-time checks. Global flows need the admin role. */
    public void save(String user, String scope, FlowDef flow) {
        save(user, scope, flow, false);
    }

    /**
     * @param copy a copy of a global flow: it keeps the limit of the original, which is allowed when the flow it
     *             replaces has none or the same one (never when it would replace another limit)
     */
    private void save(String user, String scope, FlowDef flow, boolean copy) {
        if (FlowLibrary.GLOBAL.equals(scope) && !isAdmin(user)) {
            throw new FlowException(FlowException.Kind.PERMISSION, "Only administrators manage global flows");
        }
        if (unattended(flow) && !mayOwnUnattended(user)) {
            throw new FlowException(FlowException.Kind.PERMISSION, UNATTENDED_DENIED);
        }
        if (!isAdmin(user)) {
            java.util.List<String> stored = storedLimit(scope, user, flow.name());
            if (copy ? stored != null && limitChanged(stored, flow.allowedTools()) : limitChanged(stored, flow.allowedTools())) {
                throw new FlowException(FlowException.Kind.PERMISSION, ONLY_ADMIN_LIMIT);
            }
        }
        ObjectNode doc = flow.doc().deepCopy();
        doc.put("scope", scope);
        FlowDef f = FlowDef.parse(doc.toString());
        List<String> problems = problems(user, scope, f);
        if (!problems.isEmpty()) {
            throw new FlowException(FlowException.Kind.INVALID_FLOW, "Flow '" + f.name() + "' is invalid: " + problems);
        }
        flows.save(scope, user, f);
    }

    /** The save-time checks without saving; the same list a save would refuse with. */
    public List<String> validate(String user, String scope, FlowDef flow) {
        ObjectNode doc = flow.doc().deepCopy();
        doc.put("scope", scope);
        List<String> problems = problems(user, scope, FlowDef.parse(doc.toString()));
        if (FlowLibrary.GLOBAL.equals(scope) && !isAdmin(user)) problems.add(0, "Only administrators manage global flows");
        if (unattended(flow) && !mayOwnUnattended(user)) problems.add(0, UNATTENDED_DENIED);
        if (!isAdmin(user) && limitChanged(storedLimit(scope, user, flow.name()), flow.allowedTools())) {
            problems.add(0, ONLY_ADMIN_LIMIT);
        }
        return problems;
    }

    private List<String> problems(String user, String scope, FlowDef f) {
        List<String> problems = new ArrayList<>(FlowValidator.check(f, registry));
        if (FlowLibrary.GLOBAL.equals(scope)) problems.addAll(checkActionRoles(f));
        else if (f.doc().has("roles")) problems.add("'roles' is only for global flows");
        if (usesCommands(f.doc()) && !mayRunCommands(user)) problems.add(Registry.COMMANDS_DENIED);
        problems.addAll(FlowLibrary.checkChildren(f, library, user));
        return problems;
    }

    public Registry registry() {
        return registry;
    }

    public void delete(String user, String scope, String name) {
        if (FlowLibrary.GLOBAL.equals(scope) && !isAdmin(user)) {
            throw new FlowException(FlowException.Kind.PERMISSION, "Only administrators manage global flows");
        }
        flows.delete(scope, user, name);
        // the switches of the flow go with it; a global flow was shared, so every user's go
        registry.switches().forget(FlowLibrary.GLOBAL.equals(scope) ? null : user, FlowToolSwitches.key(scope, name));
    }

    /** Copies a global flow into the user's space; independent from then on. */
    public FlowDef copyToPersonal(String user, String name, String newName) {
        FlowDef g = resolve(user, name, FlowLibrary.GLOBAL);
        ObjectNode doc = g.doc().deepCopy();
        doc.put("name", newName == null ? name : newName);
        doc.put("scope", FlowLibrary.PERSONAL);
        doc.remove("roles");
        FlowDef c = FlowDef.parse(doc.toString());
        save(user, FlowLibrary.PERSONAL, c, true);
        return c;
    }

    /** Every action a global flow references must be allowed for every user it is shared with. */
    private List<String> checkActionRoles(FlowDef f) {
        List<String> errs = new ArrayList<>();
        Set<String> shared = new HashSet<>();
        JsonNode r = f.doc().path("roles");
        if (r.isArray()) r.forEach(n -> shared.add(n.asText()));
        List<String> used = new ArrayList<>();
        collectActions(f.steps(), used);
        collectActions(f.handler().path("steps"), used);
        f.tasks().fields().forEachRemaining(e -> {
            for (String role : new String[]{"before", "after", "instead"}) {
                if (e.getValue().has(role)) used.add(e.getValue().get(role).asText());
            }
        });
        for (String a : used) {
            Set<String> allowed = registry.rolesOf(a);
            if (allowed.isEmpty()) continue;
            if (shared.isEmpty() || !allowed.containsAll(shared)) {
                errs.add("action '" + a + "' is limited to " + allowed + " but the flow is shared with "
                        + (shared.isEmpty() ? "everybody" : shared.toString()));
            }
        }
        return errs;
    }

    private static void collectActions(JsonNode steps, List<String> out) {
        for (Iterator<Map.Entry<String, JsonNode>> it = steps.fields(); it.hasNext(); ) {
            JsonNode s = it.next().getValue();
            if ("action".equals(s.path("type").asText())) out.add(s.path("action").asText());
        }
    }

    // ---- the task catalogue: same ownership rules as flows (personal: the owner; global: roles, managed by administrators)

    /**
     * One line of a task listing.
     *
     * @param vars the declared variable names
     */
    public record TaskEntry(String scope, String name, int version, String description, List<String> vars,
                            List<String> roles, boolean canEdit, boolean sharedWithYou) {
    }

    private boolean mayRun(TaskDef t, String user) {
        return isAdmin(user) || sharedWith(t, user);
    }

    /** A global task without {@code roles} is for everybody. */
    private boolean sharedWith(TaskDef t, String user) {
        JsonNode r = t.doc().path("roles");
        if (!r.isArray() || r.isEmpty()) return true;
        Set<String> mine = rolesOf.apply(user);
        for (JsonNode n : r) if (mine.contains(n.asText())) return true;
        return false;
    }

    private TaskEntry entry(TaskDef t, String scope, String user) {
        List<String> roles = new ArrayList<>();
        t.doc().path("roles").forEach(n -> roles.add(n.asText()));
        boolean global = FlowLibrary.GLOBAL.equals(scope);
        return new TaskEntry(scope, t.name(), t.version(), t.doc().path("description").asText(""),
                List.copyOf(t.vars().keySet()), global ? roles : List.of(), !global || isAdmin(user),
                !global || sharedWith(t, user));
    }

    public List<TaskEntry> listTasks(String user) {
        List<TaskEntry> out = new ArrayList<>();
        for (TaskDef t : tasks.listGlobal()) if (mayRun(t, user)) out.add(entry(t, FlowLibrary.GLOBAL, user));
        for (TaskDef t : tasks.listPersonal(user)) out.add(entry(t, FlowLibrary.PERSONAL, user));
        return out;
    }

    private static String scopeOf(String scope) {
        if (!FlowLibrary.GLOBAL.equals(scope) && !FlowLibrary.PERSONAL.equals(scope)) {
            throw new FlowException(FlowException.Kind.INVALID_FLOW, "Scope must be global or personal");
        }
        return scope;
    }

    private Optional<TaskDef> findTask(String scope, String name, String user) {
        TaskDef.checkName(name);
        return FlowLibrary.GLOBAL.equals(scopeOf(scope)) ? tasks.get(FlowLibrary.GLOBAL, null, name).filter(t -> mayRun(t, user))
                : tasks.get(FlowLibrary.PERSONAL, user, name);
    }

    /** When the name exists in both scopes the caller must say which one. */
    public TaskDef resolveTask(String user, String name, String scope) {
        if (scope != null) {
            return findTask(scope, name, user).orElseThrow(() -> new FlowException(FlowException.Kind.PERMISSION,
                    "Task '" + name + "' (" + scope + ") does not exist or is not allowed"));
        }
        Optional<TaskDef> g = findTask(FlowLibrary.GLOBAL, name, user);
        Optional<TaskDef> p = findTask(FlowLibrary.PERSONAL, name, user);
        if (g.isPresent() && p.isPresent()) {
            throw new FlowException(FlowException.Kind.INVALID_FLOW, "Task '" + name + "' exists as global and personal; state the scope");
        }
        return g.or(() -> p).orElseThrow(() -> new FlowException(FlowException.Kind.PERMISSION,
                "Task '" + name + "' does not exist or is not allowed"));
    }

    private static TaskDef withScope(TaskDef t, String scope) {
        ObjectNode doc = t.doc().deepCopy();
        doc.put("scope", scopeOf(scope));
        return TaskDef.parse(doc.toString());
    }

    private static final String ONLY_ADMIN_TASKS = "Only administrators manage global tasks";

    /** The checks a save makes, without saving; the same list a save would refuse with. */
    public List<String> validateTask(String user, String scope, TaskDef task) {
        TaskDef t = withScope(task, scope);
        List<String> problems = new ArrayList<>();
        if (FlowLibrary.GLOBAL.equals(scope) && !isAdmin(user)) problems.add(ONLY_ADMIN_TASKS);
        if (t.doc().path("unattended").asBoolean(false) && !mayOwnUnattended(user)) problems.add(UNATTENDED_DENIED);
        List<String> own = t.check();
        problems.addAll(own);
        if (own.isEmpty() && !isAdmin(user)
                && limitChanged(tasks.get(scope, user, t.name()).map(TaskDef::allowedTools).orElse(null), t.allowedTools())) {
            problems.add(0, ONLY_ADMIN_LIMIT);
        }
        if (own.isEmpty()) {
            java.util.Map<String, String> dummy = new java.util.LinkedHashMap<>();
            t.vars().keySet().forEach(k -> dummy.put(k, "x"));
            problems.addAll(problems(user, scope, t.toFlow(dummy)));
            if (problems.isEmpty()) {
                tasks.get(scope, user, t.name()).ifPresent(old -> {
                    if (t.version() < old.version()) {
                        problems.add("version " + t.version() + " is lower than the stored version " + old.version());
                    } else if (t.version() == old.version() && !withScope(old, scope).doc().equals(t.doc())) {
                        problems.add("the task changed; raise its version above " + old.version());
                    }
                });
            }
        }
        return problems;
    }

    /** Saves a task after the save-time checks. A changed task must carry a higher version than the stored one. */
    public void saveTask(String user, String scope, TaskDef task) {
        List<String> problems = validateTask(user, scope, task);
        if (!problems.isEmpty()) {
            boolean denied = problems.get(0).equals(ONLY_ADMIN_TASKS) || problems.get(0).equals(UNATTENDED_DENIED)
                    || problems.get(0).equals(ONLY_ADMIN_LIMIT);
            throw new FlowException(denied ? FlowException.Kind.PERMISSION : FlowException.Kind.INVALID_FLOW,
                    denied ? problems.get(0) : "Task '" + task.name() + "' is invalid: " + problems);
        }
        tasks.save(scope, user, withScope(task, scope));
    }

    public void deleteTask(String user, String scope, String name) {
        if (FlowLibrary.GLOBAL.equals(scopeOf(scope)) && !isAdmin(user)) {
            throw new FlowException(FlowException.Kind.PERMISSION, ONLY_ADMIN_TASKS);
        }
        tasks.delete(scope, user, TaskDef.checkName(name));
        registry.switches().forget(FlowLibrary.GLOBAL.equals(scope) ? null : user,
                FlowToolSwitches.key(scope, TASK_FLOW + name));
    }

    /** The name of the one-step flow that runs a catalogue task: its tool switches are kept under it. */
    static final String TASK_FLOW = "task:";

    /**
     * The tool limit of a flow and what the user switched off for it.
     *
     * @param allowedTools   the administrator's limit stored in the definition; null = none
     * @param disabledTools  the patterns the user switched off for themselves
     * @param canEditAllowed whether the user may change {@code allowedTools} (administrators only)
     */
    public record ToolSettings(String scope, String name, List<String> allowedTools, List<String> disabledTools,
                               boolean canEditAllowed) {
    }

    /** The limit and switches of a flow the user may see; {@code name} is {@code task:<x>} for a catalogue task. */
    public ToolSettings toolSettings(String user, String name, String scope) {
        String[] where = new String[2];
        List<String> allowed = limitOf(user, name, scope, where);
        return new ToolSettings(where[0], name, allowed, registry.switches().disabled(user, FlowToolSwitches.key(where[0], name)),
                isAdmin(user));
    }

    /** Replaces the user's own switched-off tools of a flow the user may see; the administrator's limit is untouched. */
    public void setDisabledTools(String user, String name, String scope, List<String> patterns) {
        String[] where = new String[2];
        limitOf(user, name, scope, where);
        registry.switches().setDisabled(user, FlowToolSwitches.key(where[0], name), patterns);
    }

    private List<String> limitOf(String user, String name, String scope, String[] where) {
        if (name != null && name.startsWith(TASK_FLOW)) {
            TaskDef t = resolveTask(user, name.substring(TASK_FLOW.length()), scope);
            where[0] = t.scope();
            return t.allowedTools();
        }
        FlowDef f = resolve(user, name, scope);
        where[0] = f.scope();
        return f.allowedTools();
    }

    /**
     * The one-step flow that runs a catalogue task, and its variables as the flow input. A global task runs as the
     * starting user; an unattended one only for a user who may own one.
     *
     * @param version null, or the version the caller expects; a different stored version refuses the run
     */
    private Map.Entry<FlowDef, ObjectNode> taskRun(String user, String name, String scope, Integer version, JsonNode vars) {
        TaskDef t = resolveTask(user, name, scope);
        if (version != null && version != t.version()) {
            throw new FlowException(FlowException.Kind.INVALID_FLOW,
                    "Task '" + name + "' is at version " + t.version() + ", not " + version);
        }
        List<String> problems = t.check();
        if (!problems.isEmpty()) throw new FlowException(FlowException.Kind.INVALID_FLOW, "Task '" + name + "' is invalid: " + problems);
        java.util.Map<String, String> values = t.bind(vars);
        ObjectNode in = Json.M.createObjectNode();
        values.forEach(in::put);
        return Map.entry(runnable(user, t.toFlow(values)), in);
    }

    /** Stores a run of one catalogue task without walking it; {@link #proceed} walks it. Returns the run id. */
    public String prepareTask(String user, String name, String scope, Integer version, JsonNode vars) {
        var r = taskRun(user, name, scope, version, vars);
        return engine.prepare(r.getKey(), r.getValue(), user, Map.of()).runId;
    }

    /** Runs one catalogue task to its end or its first question, on the calling thread. */
    public FlowEngine.RunResult startTask(String user, String name, String scope, Integer version, JsonNode vars) {
        var r = taskRun(user, name, scope, version, vars);
        return engine.run(r.getKey(), r.getValue(), user);
    }

    // ---- runs: always the starter's

    public FlowEngine.RunResult start(String user, String name, String scope, JsonNode input) {
        return engine.run(runnable(user, resolve(user, name, scope)), input, user);
    }

    /**
     * A flow marked unattended runs only for an owner who may have one (checked again here: the role may have lost the
     * flag since the flow was saved). A global flow was saved by an administrator; a personal one belongs to the user.
     */
    private FlowDef runnable(String user, FlowDef flow) {
        if (unattended(flow) && FlowLibrary.PERSONAL.equals(flow.scope()) && !mayOwnUnattended(user)) {
            throw new FlowException(FlowException.Kind.PERMISSION, UNATTENDED_DENIED);
        }
        return flow;
    }

    /** Stores a new run without walking it; {@link #proceed} walks it. Returns the run id. */
    public String prepare(String user, String name, String scope, JsonNode input) {
        return engine.prepare(runnable(user, resolve(user, name, scope)), input, user, Map.of()).runId;
    }

    /** Records the answer of a waiting run without walking it; {@link #proceed} walks it. */
    public void accept(String user, String runId, JsonNode answer) {
        run(user, runId);
        engine.accept(runId, answer, user);
    }

    public void proceed(String user, String runId) {
        run(user, runId);
        engine.proceed(runId);
    }

    public List<RunRecord> runs(String user) {
        return engine.store().list(user);
    }

    public List<RunRecord> waiting(String user) {
        return engine.store().waiting(user);
    }

    /** Another user's run looks exactly like a run that does not exist. */
    public RunRecord run(String user, String runId) {
        return engine.store().load(runId).filter(r -> r.user.equals(user)).orElseThrow(() ->
                new FlowException(FlowException.Kind.INVALID_FLOW, "Unknown run " + runId));
    }

    public FlowEngine.RunResult answer(String user, String runId, JsonNode answer) {
        run(user, runId);
        return engine.resume(runId, answer, user);
    }

    public FlowEngine.RequestOutcome request(String user, String runId, String kind, JsonNode payload) {
        run(user, runId);
        return engine.request(runId, kind, payload, user);
    }

    public void cancel(String user, String runId) {
        run(user, runId);
        engine.cancel(runId);
    }

    /** The processes sharing the run store (see {@link RunNodes}). */
    public Workflows nodes(RunNodes nodes) {
        engine.nodes(nodes);
        return this;
    }

    public RunNodes nodes() {
        return engine.nodes();
    }

    /** System task: ends the waiting runs whose waiting time passed. */
    public List<FlowEngine.RunResult> expire(long nowMs) {
        return engine.expire(nowMs);
    }

    /**
     * System task: continues the runs a stopped process left pending or running. {@code own}: those of this node (a
     * restart; nothing of this process walks them yet). Otherwise those of nodes no longer alive, and those stored
     * without a node.
     */
    public List<FlowEngine.RunResult> recover(boolean own) {
        RunNodes n = engine.nodes();
        String self = n.nodeId();
        return engine.recover(own ? r -> self.equals(r.node)
                : r -> r.node == null || (!self.equals(r.node) && !n.alive(r.node)));
    }

    /** Every stored run; for system tasks only. */
    List<RunRecord> allRuns() {
        return engine.store().listAll();
    }

    /** A run of any user; for system tasks only. */
    java.util.Optional<RunRecord> find(String runId) {
        return engine.store().load(runId);
    }

    /**
     * A deleted user: cancels every run of theirs that has not ended (children go with their parent), then removes all
     * their runs. Idempotent, so a failed delete of the user can be retried.
     */
    public void dropUser(String user) {
        if (user == null || user.isBlank()) throw new IllegalArgumentException("no user");
        for (RunRecord r : engine.store().list(user)) {
            if (r.status.equals(RunRecord.PENDING) || r.status.equals(RunRecord.RUNNING)
                    || r.status.equals(RunRecord.WAITING)) {
                engine.cancel(r.runId);
            }
        }
        for (RunRecord r : engine.store().list(user)) engine.store().delete(r.runId);
    }

    /** The history of a run, as stored. */
    public ArrayNode history(String user, String runId) {
        return run(user, runId).history;
    }

    /** Names of the {@code {{input.x}}} slots a flow expects. */
    public static Set<String> inputs(FlowDef f) {
        Set<String> out = new java.util.TreeSet<>();
        var m = java.util.regex.Pattern.compile("\\{\\{\\s*input\\.([A-Za-z0-9_]+)").matcher(f.doc().toString());
        while (m.find()) out.add(m.group(1));
        return out;
    }
}
