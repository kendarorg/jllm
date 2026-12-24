package org.kendar.llm.workflows;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.workflows.RunStartGate;
import org.kendar.llm.harness.workflows.RunsDisabledException;
import org.kendar.llm.harness.workflows.WorkflowApi;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** The engine's {@link WorkflowApi}: a thin JSON view over {@link Workflows}. */
public final class WorkflowApiImpl implements WorkflowApi {
    private final Workflows workflows;
    private final ConcurrentHashMap<String, Set<String>> roles;
    private final java.util.function.Supplier<RunStartGate> gate;

    private WorkflowApiImpl(Workflows workflows, ConcurrentHashMap<String, Set<String>> roles,
                            java.util.function.Supplier<RunStartGate> gate) {
        this.workflows = workflows;
        this.roles = roles;
        this.gate = gate;
    }

    /** Builds the facade and the API together; the host's roles arrive with every call. */
    public static WorkflowApiImpl create(Registry registry, RunStore runs, FlowStore flows, TaskStore tasks,
                                         java.util.function.Supplier<String> adminRole,
                                         java.util.function.Predicate<Set<String>> mayRunUnattended) {
        return create(registry, runs, flows, tasks, adminRole, mayRunUnattended, () -> null);
    }

    /**
     * @param gate the kill switch of the host, read at each call (it may be published after the plugin loads); a null
     *             value or no gate = runs are never refused
     */
    public static WorkflowApiImpl create(Registry registry, RunStore runs, FlowStore flows, TaskStore tasks,
                                         java.util.function.Supplier<String> adminRole,
                                         java.util.function.Predicate<Set<String>> mayRunUnattended,
                                         java.util.function.Supplier<RunStartGate> gate) {
        return create(registry, runs, flows, tasks, adminRole, mayRunUnattended, null, gate);
    }

    /** As above, with the roles (besides administrators) that may run shell commands; null: administrators only. */
    public static WorkflowApiImpl create(Registry registry, RunStore runs, FlowStore flows, TaskStore tasks,
                                         java.util.function.Supplier<String> adminRole,
                                         java.util.function.Predicate<Set<String>> mayRunUnattended,
                                         java.util.function.Predicate<Set<String>> commandRoles,
                                         java.util.function.Supplier<RunStartGate> gate) {
        ConcurrentHashMap<String, Set<String>> roles = new ConcurrentHashMap<>();
        return new WorkflowApiImpl(new Workflows(registry, runs, flows, tasks,
                u -> roles.getOrDefault(u, Set.of()), adminRole, mayRunUnattended, commandRoles), roles, gate);
    }

    /** Remembers the caller and refuses when an administrator switched runs off (administrators are never refused). */
    private void whoStarts(String user, Set<String> r) {
        who(user, r);
        RunStartGate g = gate.get();
        String refusal = g == null ? null : g.refusal(workflows.isAdmin(user));
        if (refusal != null) throw new RunsDisabledException(refusal);
    }

    public Workflows workflows() {
        return workflows;
    }

    private void who(String user, Set<String> r) {
        roles.put(user, r == null ? Set.of() : Set.copyOf(r));
    }

    @Override
    public JsonNode list(String user, Set<String> r) {
        who(user, r);
        ArrayNode a = Json.M.createArrayNode();
        for (Workflows.Entry e : workflows.list(user)) {
            ObjectNode o = a.addObject().put("scope", e.scope()).put("name", e.name());
            ArrayNode rl = o.putArray("roles");
            e.roles().forEach(rl::add);
            o.put("canEdit", e.canEdit()).put("sharedWithYou", e.sharedWithYou());
        }
        return a;
    }

    @Override
    public JsonNode validate(String user, Set<String> r, String scope, JsonNode flow) {
        who(user, r);
        ObjectNode o = Json.M.createObjectNode();
        ArrayNode errs = o.putArray("errors");
        try {
            workflows.validate(user, scope, FlowDef.parse(flow.toString())).forEach(errs::add);
        } catch (FlowException e) {
            errs.add(e.getMessage());
        }
        return o;
    }

    @Override
    public JsonNode catalog(String user, Set<String> r) {
        who(user, r);
        Registry reg = workflows.registry();
        ObjectNode o = Json.M.createObjectNode();
        ArrayNode actions = o.putArray("actions");
        for (String n : reg.actionNames()) {
            ObjectNode a = actions.addObject().put("name", n).put("asks", reg.asks(n));
            ArrayNode rl = a.putArray("roles");
            reg.rolesOf(n).stream().sorted().forEach(rl::add);
        }
        ArrayNode choosers = o.putArray("choosers");
        for (String n : reg.chooserNames()) choosers.addObject().put("name", n).put("asks", reg.chooserAsks(n));
        o.put("canManageGlobal", workflows.isAdmin(user));
        return o;
    }

    @Override
    public JsonNode flow(String user, Set<String> r, String name, String scope) {
        who(user, r);
        return workflows.resolve(user, name, scope).doc();
    }

    @Override
    public List<String> inputs(String user, Set<String> r, String name, String scope) {
        who(user, r);
        return List.copyOf(Workflows.inputs(workflows.resolve(user, name, scope)));
    }

    @Override
    public JsonNode toolSettings(String user, Set<String> r, String name, String scope) {
        who(user, r);
        Workflows.ToolSettings s = workflows.toolSettings(user, name, scope);
        ObjectNode o = Json.M.createObjectNode().put("scope", s.scope()).put("name", s.name());
        if (s.allowedTools() == null) o.putNull("allowedTools");
        else {
            ArrayNode a = o.putArray("allowedTools");
            s.allowedTools().forEach(a::add);
        }
        ArrayNode d = o.putArray("disabledTools");
        s.disabledTools().forEach(d::add);
        o.put("canEditAllowed", s.canEditAllowed());
        return o;
    }

    @Override
    public void setDisabledTools(String user, Set<String> r, String name, String scope, JsonNode disabledTools) {
        who(user, r);
        if (disabledTools == null || !disabledTools.isArray()) {
            throw new IllegalArgumentException("'disabledTools' must be a list of tool name patterns");
        }
        List<String> l = new java.util.ArrayList<>();
        for (JsonNode n : disabledTools) {
            if (!n.isTextual()) throw new IllegalArgumentException("A tool pattern must be text");
            l.add(n.asText());
        }
        workflows.setDisabledTools(user, name, scope, l);
    }

    @Override
    public void save(String user, Set<String> r, String scope, JsonNode flow) {
        who(user, r);
        workflows.save(user, scope, FlowDef.parse(flow.toString()));
    }

    @Override
    public void delete(String user, Set<String> r, String scope, String name) {
        who(user, r);
        workflows.delete(user, scope, name);
    }

    @Override
    public JsonNode copy(String user, Set<String> r, String name, String newName) {
        who(user, r);
        return workflows.copyToPersonal(user, name, newName).doc();
    }

    @Override
    public JsonNode tasks(String user, Set<String> r) {
        who(user, r);
        ArrayNode a = Json.M.createArrayNode();
        for (Workflows.TaskEntry e : workflows.listTasks(user)) {
            ObjectNode o = a.addObject().put("scope", e.scope()).put("name", e.name()).put("version", e.version());
            o.put("description", e.description());
            ArrayNode vs = o.putArray("vars");
            e.vars().forEach(vs::add);
            ArrayNode rl = o.putArray("roles");
            e.roles().forEach(rl::add);
            o.put("canEdit", e.canEdit()).put("sharedWithYou", e.sharedWithYou());
        }
        return a;
    }

    @Override
    public JsonNode task(String user, Set<String> r, String name, String scope) {
        who(user, r);
        return workflows.resolveTask(user, name, scope).doc();
    }

    @Override
    public JsonNode validateTask(String user, Set<String> r, String scope, JsonNode task) {
        who(user, r);
        ObjectNode o = Json.M.createObjectNode();
        ArrayNode errs = o.putArray("errors");
        try {
            workflows.validateTask(user, scope, TaskDef.parse(task.toString())).forEach(errs::add);
        } catch (FlowException e) {
            errs.add(e.getMessage());
        }
        return o;
    }

    @Override
    public void saveTask(String user, Set<String> r, String scope, JsonNode task) {
        who(user, r);
        workflows.saveTask(user, scope, TaskDef.parse(task.toString()));
    }

    @Override
    public void deleteTask(String user, Set<String> r, String scope, String name) {
        who(user, r);
        workflows.deleteTask(user, scope, name);
    }

    @Override
    public JsonNode prepareTaskRun(String user, Set<String> r, String name, String scope, Integer version, JsonNode vars) {
        whoStarts(user, r);
        return view(workflows.run(user, workflows.prepareTask(user, name, scope, version, vars)));
    }

    @Override
    public JsonNode start(String user, Set<String> r, String name, String scope, JsonNode input, JsonNode chatHistory) {
        whoStarts(user, r);
        ObjectNode in = input != null && input.isObject() ? ((ObjectNode) input).deepCopy() : Json.M.createObjectNode();
        if (chatHistory != null) in.set("chat", chatHistory); // optional input; never part of the flow history
        return view(workflows.run(user, workflows.start(user, name, scope, in).runId()));
    }

    @Override
    public JsonNode prepareStart(String user, Set<String> r, String name, String scope, JsonNode input) {
        whoStarts(user, r);
        ObjectNode in = input != null && input.isObject() ? ((ObjectNode) input).deepCopy() : Json.M.createObjectNode();
        return view(workflows.run(user, workflows.prepare(user, name, scope, in)));
    }

    @Override
    public void prepareAnswer(String user, Set<String> r, String runId, JsonNode answer) {
        whoStarts(user, r);
        workflows.accept(user, runId, answer);
    }

    @Override
    public JsonNode proceed(String user, Set<String> r, String runId) {
        whoStarts(user, r);
        workflows.proceed(user, runId);
        return view(workflows.run(user, runId));
    }

    @Override
    public JsonNode answer(String user, Set<String> r, String runId, JsonNode answer) {
        whoStarts(user, r);
        workflows.answer(user, runId, answer);
        return view(workflows.run(user, runId));
    }

    @Override
    public JsonNode request(String user, Set<String> r, String runId, String kind, JsonNode payload) {
        whoStarts(user, r);
        FlowEngine.RequestOutcome o = workflows.request(user, runId, kind, payload);
        ObjectNode v = view(workflows.run(user, runId));
        v.put("handledBy", String.valueOf(o.handledBy())).put("action", String.valueOf(o.action()));
        if (o.answer() != null) v.set("answer", o.answer());
        return v;
    }

    @Override
    public void cancel(String user, Set<String> r, String runId) {
        who(user, r);
        workflows.cancel(user, runId);
    }

    @Override
    public JsonNode runs(String user, Set<String> r) {
        who(user, r);
        ArrayNode a = Json.M.createArrayNode();
        workflows.runs(user).forEach(x -> a.add(view(x)));
        return a;
    }

    @Override
    public JsonNode waiting(String user, Set<String> r) {
        who(user, r);
        ArrayNode a = Json.M.createArrayNode();
        workflows.waiting(user).forEach(x -> a.add(view(x)));
        return a;
    }

    @Override
    public JsonNode run(String user, Set<String> r, String runId) {
        who(user, r);
        return view(workflows.run(user, runId));
    }

    @Override
    public JsonNode history(String user, Set<String> r, String runId) {
        who(user, r);
        return workflows.history(user, runId);
    }

    /** While an administrator switched runs off, the host walks nothing either: refused like a start, asked again later. */
    private void refuseWhenRunsOff() {
        RunStartGate g = gate.get();
        String refusal = g == null ? null : g.refusal(false);
        if (refusal != null) throw new RunsDisabledException(refusal);
    }

    @Override
    public JsonNode expireWaiting(java.time.Duration period) {
        ArrayNode out = Json.M.createArrayNode();
        refuseWhenRunsOff();
        workflows.nodes().runAsLeader("flow-expire", period, () -> {
            seedRoles();
            workflows.expire(System.currentTimeMillis()).forEach(r -> out.add(changed(r.runId())));
        });
        return out;
    }

    @Override
    public JsonNode recoverRuns(boolean atStart, java.time.Duration period) {
        ArrayNode out = Json.M.createArrayNode();
        refuseWhenRunsOff();
        if (atStart) {
            seedRoles();
            workflows.recover(true).forEach(r -> out.add(changed(r.runId())));
        }
        workflows.nodes().runAsLeader("flow-recover", period, () -> {
            seedRoles();
            workflows.recover(false).forEach(r -> out.add(changed(r.runId())));
        });
        return out;
    }

    /**
     * A walk the host starts has no caller: the owner's roles are those seen at their last call in this process, else
     * the ones the run recorded at that call (a restart forgets the first).
     */
    private void seedRoles() {
        for (RunRecord r : workflows.allRuns()) {
            if (r.ownerRoles == null || RunRecord.COMPLETED.equals(r.status) || RunRecord.FAILED.equals(r.status)
                    || RunRecord.CANCELLED.equals(r.status)) continue;
            Set<String> s = new java.util.HashSet<>();
            r.ownerRoles.forEach(n -> s.add(n.asText()));
            roles.putIfAbsent(r.user, Set.copyOf(s));
        }
    }

    /** What the host tells the owner's streams about a run it walked. */
    private ObjectNode changed(String runId) {
        RunRecord rec = workflows.find(runId).orElse(null);
        ObjectNode o = Json.M.createObjectNode().put("runId", runId);
        if (rec == null) return o.put("status", RunRecord.CANCELLED);
        return o.put("user", rec.user).put("status", rec.status).put("waiting", workflows.waiting(rec.user).size());
    }

    static ObjectNode view(RunRecord rec) {
        ObjectNode o = Json.M.createObjectNode();
        o.put("runId", rec.runId).put("status", rec.status).put("flow", rec.flow.path("name").asText(""));
        o.put("user", rec.user);
        o.put("startedAt", rec.startedAt).put("endedAt", rec.endedAt);
        if (rec.pending != null) o.set("pending", rec.pending);
        if (rec.result != null) o.set("result", rec.result);
        if (rec.error != null) o.set("error", rec.error);
        if (rec.parentRunId != null) o.put("parentRunId", rec.parentRunId);
        if (rec.pinned != null) o.set("pinned", rec.pinned);
        if (rec.drift != null) o.set("drift", rec.drift);
        return o;
    }
}
