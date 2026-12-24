package org.kendar.llm.workflowweb;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import org.kendar.llm.harness.plugin.MenuItem;
import org.kendar.llm.harness.plugin.PluginDescriptor;
import org.kendar.llm.harness.plugin.PluginMenu;
import org.kendar.llm.harness.plugin.PluginSwitch;
import org.kendar.llm.harness.plugin.ServiceRegistry;
import org.kendar.llm.harness.plugin.SettingField;
import org.kendar.llm.harness.plugin.WebContext;
import org.kendar.llm.harness.plugin.WebPlugin;
import org.kendar.llm.harness.plugin.WebRequest;
import org.kendar.llm.harness.plugin.WebResponse;
import org.kendar.llm.harness.workflows.WorkflowApi;

/**
 * The flows plugin on the web: its endpoints, and the Flows, Tasks and Runs screens in {@code webui}. All logic (running,
 * choosing, storing) is the engine's, reached through {@link WorkflowApi}; this module maps HTTP to it and pushes live
 * events.
 *
 * <pre>
 * GET    /flows                         flows the user may run, both scopes ({scope,name,roles,canEdit,sharedWithYou})
 * GET    /catalog                       registered actions and choosers, canManageGlobal
 * POST   /flows/validate                {scope, flow}: the save-time problems, nothing stored
 * GET    /flows/{scope}/{name}          definition        GET .../inputs   expected inputs
 * PUT    /flows/{scope}                 save (body = flow; global needs admin; a changed allowedTools needs admin)
 * GET    /flows/{scope}/{name}/tools    {allowedTools|null, disabledTools, canEditAllowed}: the limit and the user's switches
 * PUT    /flows/{scope}/{name}/tools    {disabledTools}: the user's own switched-off tools (never the limit)
 * DELETE /flows/{scope}/{name}
 * POST   /flows/{name}/copy             copy a global flow to the user ({newName})
 * GET    /tasks                         catalogue tasks the user may run ({scope,name,version,description,vars,roles,canEdit,sharedWithYou})
 * POST   /tasks/validate               {scope, task}: the save-time problems, nothing stored
 * GET    /tasks/{scope}/{name}          definition        GET|PUT .../tools  as for flows
 * PUT    /tasks/{scope}                 save (body = task; global needs admin; a changed task needs a higher version)
 * DELETE /tasks/{scope}/{name}
 * POST   /tasks/{name}/run              {scope?, version?, vars?}: runs one task without a flow; answer it like any run
 * POST   /runs                          {name, scope?, input?}
 * GET    /runs, /runs/{id}, /runs/{id}/history
 * POST   /runs/{id}/answer              {answer}
 * POST   /runs/{id}/requests            {kind, payload}
 * POST   /runs/{id}/cancel
 * GET    /waiting, /waiting/count       what waits for the user
 * GET    events (host)                  SSE: "run" {runId,status}, "waiting" {count}
 * </pre>
 *
 * <p>A sweep runs right after the start and then every {@code sweepSeconds} (setting, default 30): it continues runs
 * left pending or running by a stopped process and ends the waits whose time passed (see {@link #close}).
 */
public final class WorkflowWebPlugin implements WebPlugin {
    public static final String ID = "jllm-workflow-web";
    private static final String ENGINE = "jllm-workflows";

    @Override
    public String id() {
        return ID;
    }

    @Override
    public PluginDescriptor describe() {
        return new PluginDescriptor("The screens and the web API of the flows: list, edit, start and answer flows and tasks from the "
                + "browser. It needs the jllm-workflows plugin.",
                List.of(SettingField.of("sweepSeconds", SettingField.Type.NUMBER, "Sweep period (seconds)")
                        .withHelp("How often waits whose time passed are ended and the runs of a stopped server continued; "
                                + "above 0")
                        .withDefault(DEFAULT_SWEEP.toSeconds()).withRange(0, null)), null,
                new PluginMenu("/webui/", List.of(
                        new MenuItem("flows", "Flows", null, 10, "components/FlowsPanel.js"),
                        new MenuItem("tasks", "Tasks", null, 20, "components/TasksPanel.js"),
                        new MenuItem("runs", "Runs", null, 30, "components/WorkflowsPanel.js")), "flows.css", "start.js"));
    }

    @Override
    public void validateSettings(JsonNode settings) {
        sweepPeriod(settings);
    }

    /** The setting {@code sweepSeconds}; throws {@link IllegalArgumentException} when it is not positive. */
    static java.time.Duration sweepPeriod(JsonNode settings) {
        double seconds = settings == null ? DEFAULT_SWEEP.toSeconds()
                : settings.path("sweepSeconds").asDouble(DEFAULT_SWEEP.toSeconds());
        if (!(seconds > 0)) throw new IllegalArgumentException("sweepSeconds must be positive");
        return java.time.Duration.ofMillis(Math.max(1, Math.round(seconds * 1000)));
    }

    @Override
    public void install(WebContext ctx) {
        WorkflowApi api = ctx.services().lookup(WorkflowApi.class).orElseThrow(() -> new IllegalStateException(
                "needs the jllm-workflows plugin, which is missing or disabled"));
        var events = ctx.events();

        route(ctx, "GET", "/flows", r -> ok(api.list(r.user(), r.roles())));
        route(ctx, "GET", "/catalog", r -> ok(api.catalog(r.user(), r.roles())));
        route(ctx, "POST", "/flows/validate", r -> {
            JsonNode b = need(r);
            if (!b.path("flow").isObject()) throw new IllegalArgumentException("'flow' must be an object");
            String scope = text(b, "scope");
            return ok(api.validate(r.user(), r.roles(), scope == null ? "personal" : scope, b.get("flow")));
        });
        route(ctx, "GET", "/flows/{scope}/{name}", r -> ok(api.flow(r.user(), r.roles(), r.param("name"), r.param("scope"))));
        route(ctx, "GET", "/flows/{scope}/{name}/inputs", r -> {
            ArrayNode a = JsonNodeFactory.instance.arrayNode();
            api.inputs(r.user(), r.roles(), r.param("name"), r.param("scope")).forEach(a::add);
            return ok(a);
        });
        route(ctx, "GET", "/flows/{scope}/{name}/tools", r ->
                ok(api.toolSettings(r.user(), r.roles(), r.param("name"), r.param("scope"))));
        route(ctx, "PUT", "/flows/{scope}/{name}/tools", r -> {
            api.setDisabledTools(r.user(), r.roles(), r.param("name"), r.param("scope"), need(r).path("disabledTools"));
            return ok(api.toolSettings(r.user(), r.roles(), r.param("name"), r.param("scope")));
        });
        route(ctx, "GET", "/tasks/{scope}/{name}/tools", r ->
                ok(api.toolSettings(r.user(), r.roles(), "task:" + r.param("name"), r.param("scope"))));
        route(ctx, "PUT", "/tasks/{scope}/{name}/tools", r -> {
            api.setDisabledTools(r.user(), r.roles(), "task:" + r.param("name"), r.param("scope"), need(r).path("disabledTools"));
            return ok(api.toolSettings(r.user(), r.roles(), "task:" + r.param("name"), r.param("scope")));
        });
        route(ctx, "PUT", "/flows/{scope}", r -> {
            api.save(r.user(), r.roles(), r.param("scope"), need(r));
            return ok(obj().put("saved", true));
        });
        route(ctx, "DELETE", "/flows/{scope}/{name}", r -> {
            api.delete(r.user(), r.roles(), r.param("scope"), r.param("name"));
            return ok(obj().put("deleted", true));
        });
        route(ctx, "POST", "/flows/{name}/copy", r -> ok(api.copy(r.user(), r.roles(), r.param("name"),
                text(r.body(), "newName"))));

        route(ctx, "GET", "/tasks", r -> ok(api.tasks(r.user(), r.roles())));
        route(ctx, "POST", "/tasks/validate", r -> {
            JsonNode b = need(r);
            if (!b.path("task").isObject()) throw new IllegalArgumentException("'task' must be an object");
            String scope = text(b, "scope");
            return ok(api.validateTask(r.user(), r.roles(), scope == null ? "personal" : scope, b.get("task")));
        });
        route(ctx, "GET", "/tasks/{scope}/{name}", r -> ok(api.task(r.user(), r.roles(), r.param("name"), r.param("scope"))));
        route(ctx, "PUT", "/tasks/{scope}", r -> {
            api.saveTask(r.user(), r.roles(), r.param("scope"), need(r));
            return ok(obj().put("saved", true));
        });
        route(ctx, "DELETE", "/tasks/{scope}/{name}", r -> {
            api.deleteTask(r.user(), r.roles(), r.param("scope"), r.param("name"));
            return ok(obj().put("deleted", true));
        });
        route(ctx, "POST", "/tasks/{name}/run", r -> {
            JsonNode b = r.body() == null || r.body().isNull() ? obj() : need(r);
            JsonNode v = b.path("version");
            if (!v.isMissingNode() && !v.isNull() && !v.isInt()) throw new IllegalArgumentException("'version' must be a whole number");
            JsonNode run = api.prepareTaskRun(r.user(), r.roles(), r.param("name"), text(b, "scope"),
                    v.isInt() ? v.asInt() : null, b.path("vars").isMissingNode() ? null : b.get("vars"));
            changed(api, events, r.user(), r.roles(), run);
            background(api, events, r.user(), r.roles(), run.path("runId").asText());
            return ok(run);
        });

        route(ctx, "POST", "/runs", r -> {
            JsonNode b = need(r);
            JsonNode run = api.prepareStart(r.user(), r.roles(), text(b, "name"), text(b, "scope"),
                    b.path("input").isMissingNode() ? null : b.get("input"));
            changed(api, events, r.user(), r.roles(), run);
            background(api, events, r.user(), r.roles(), run.path("runId").asText());
            return ok(run);
        });
        route(ctx, "GET", "/runs", r -> ok(api.runs(r.user(), r.roles())));
        route(ctx, "GET", "/runs/{id}", r -> ok(api.run(r.user(), r.roles(), r.param("id"))));
        route(ctx, "GET", "/runs/{id}/history", r -> ok(api.history(r.user(), r.roles(), r.param("id"))));
        route(ctx, "POST", "/runs/{id}/answer", r -> {
            api.prepareAnswer(r.user(), r.roles(), r.param("id"), need(r).path("answer"));
            JsonNode run = api.run(r.user(), r.roles(), r.param("id"));
            changed(api, events, r.user(), r.roles(), run);
            background(api, events, r.user(), r.roles(), r.param("id"));
            return ok(run);
        });
        route(ctx, "POST", "/runs/{id}/requests", r -> {
            JsonNode b = need(r);
            JsonNode run = api.request(r.user(), r.roles(), r.param("id"), text(b, "kind"), b.path("payload"));
            changed(api, events, r.user(), r.roles(), run);
            return ok(run);
        });
        route(ctx, "POST", "/runs/{id}/cancel", r -> {
            api.cancel(r.user(), r.roles(), r.param("id"));
            JsonNode run = api.run(r.user(), r.roles(), r.param("id"));
            changed(api, events, r.user(), r.roles(), run);
            return ok(run);
        });
        route(ctx, "GET", "/waiting", r -> ok(api.waiting(r.user(), r.roles())));
        route(ctx, "GET", "/waiting/count", r -> ok(obj().put("count", api.waiting(r.user(), r.roles()).size())));
        sweepPeriod(ctx.settings()); // a bad value stops the start
        startSweep(api, events, ctx.pluginSettings(), ctx.services());
    }

    /** Default period of the sweep that ends overdue waits and continues runs a stopped process left. */
    static final java.time.Duration DEFAULT_SWEEP = java.time.Duration.ofSeconds(30);

    /** How soon a changed period is noticed. */
    private static final java.time.Duration SETTING_CHECK = java.time.Duration.ofSeconds(1);

    private java.util.concurrent.ScheduledThreadPoolExecutor sweeper;
    private boolean startRecovered;

    /**
     * The sweep: right after the start, then every {@code sweepSeconds} (setting; default 30). It continues the runs
     * this node left pending or running before it stopped (until that has been done once) and those of nodes that are
     * gone, and it ends the waiting runs whose {@code waitMs} passed. Stopped by {@link #close}.
     */
    private synchronized void startSweep(WorkflowApi api, org.kendar.llm.harness.plugin.PluginEvents events,
                                         org.kendar.llm.harness.plugin.PluginSettings settings, ServiceRegistry services) {
        sweeper = new java.util.concurrent.ScheduledThreadPoolExecutor(1, rn -> {
            Thread t = new Thread(rn, "flow-sweep");
            t.setDaemon(true);
            return t;
        });
        sweeper.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        sweeper.execute(() -> {
            sweep(api, events, services, period(settings));
            next(api, events, settings, services, System.nanoTime());
        });
    }

    /** Waits for the end of the period, at most {@link #SETTING_CHECK} at a time: the setting may change meanwhile. */
    private synchronized void next(WorkflowApi api, org.kendar.llm.harness.plugin.PluginEvents events,
                                   org.kendar.llm.harness.plugin.PluginSettings settings, ServiceRegistry services,
                                   long lastEnd) {
        if (sweeper == null) return; // closed
        java.time.Duration left = period(settings).minusNanos(System.nanoTime() - lastEnd);
        java.time.Duration wait = left.compareTo(SETTING_CHECK) < 0 ? left : SETTING_CHECK;
        sweeper.schedule(() -> {
            long end = lastEnd;
            java.time.Duration period = period(settings);
            if (System.nanoTime() - lastEnd >= period.toNanos()) {
                sweep(api, events, services, period);
                end = System.nanoTime();
            }
            next(api, events, settings, services, end);
        }, Math.max(1, wait.toMillis()), java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    /** No sweep while one of the two plugins is switched off; the next period asks again. */
    private static boolean on(ServiceRegistry services) {
        return engineOn(services) && PluginSwitch.isOn(services, ID);
    }

    /** Whether the plugin that runs the flows is on. */
    private static boolean engineOn(ServiceRegistry services) {
        return PluginSwitch.isOn(services, ENGINE);
    }

    /** The period as it is set now. */
    private static java.time.Duration period(org.kendar.llm.harness.plugin.PluginSettings settings) {
        try {
            return sweepPeriod(settings.effective((String) null));
        } catch (RuntimeException e) { // boundary: scheduler: unreadable settings must not stop the sweep
            System.getLogger(ID).log(System.Logger.Level.WARNING, "sweepSeconds cannot be read, using the default: " + e);
            return DEFAULT_SWEEP;
        }
    }

    private void sweep(WorkflowApi api, org.kendar.llm.harness.plugin.PluginEvents events, ServiceRegistry services,
                       java.time.Duration period) {
        try {
            if (!on(services)) return;
            notify(events, api.recoverRuns(!startRecovered, period));
            startRecovered = true;
            notify(events, api.expireWaiting(period));
        } catch (org.kendar.llm.harness.workflows.RunsDisabledException e) { // runs are off: the next period asks again
            System.getLogger(ID).log(System.Logger.Level.DEBUG, "flow sweep skipped: " + e.getMessage());
        } catch (RuntimeException e) { // boundary: scheduler top level: a failing sweep must not stop the next ones
            System.getLogger(ID).log(System.Logger.Level.ERROR, "flow sweep failed: " + e, e);
        }
    }

    /** The owners' streams hear about the runs the sweep walked. */
    private static void notify(org.kendar.llm.harness.plugin.PluginEvents events, JsonNode walked) {
        for (JsonNode w : walked) {
            String user = w.path("user").asText(null);
            if (user == null) continue;
            events.push(user, "run", obj().put("runId", w.path("runId").asText()).put("status", w.path("status").asText()));
            events.push(user, "waiting", obj().put("count", w.path("waiting").asInt()));
        }
    }

    @Override
    public synchronized void close() {
        // no interrupt: a walk in progress ends its step (an interrupted retry wait would fail the step)
        if (sweeper != null) sweeper.shutdown();
        sweeper = null;
    }

    /** A run changed: tell the user's open streams, with the new number of questions waiting. */
    private static void changed(WorkflowApi api, org.kendar.llm.harness.plugin.PluginEvents events, String user,
                                java.util.Set<String> roles, JsonNode run) {
        events.push(user, "run", obj().put("runId", run.path("runId").asText())
                .put("status", run.path("status").asText()));
        events.push(user, "waiting", obj().put("count", api.waiting(user, roles).size()));
    }

    /** Runs are walked here, aside from the request and chat threads; the user's streams hear when it ends. */
    private static final java.util.concurrent.ExecutorService RUNNER = java.util.concurrent.Executors.newCachedThreadPool(rn -> {
        Thread t = new Thread(rn, "flow-runner");
        t.setDaemon(true);
        return t;
    });

    private static void background(WorkflowApi api, org.kendar.llm.harness.plugin.PluginEvents events, String user,
                                    java.util.Set<String> roles, String runId) {
        java.util.Set<String> rl = java.util.Set.copyOf(roles);
        RUNNER.execute(() -> {
            try {
                changed(api, events, user, rl, api.proceed(user, rl, runId));
            } catch (RuntimeException e) { // boundary: flow thread top level: the run is marked failed
                System.getLogger(ID).log(System.Logger.Level.ERROR, "flow run " + runId + " failed: " + e, e);
                try { changed(api, events, user, rl, api.run(user, rl, runId)); } catch (RuntimeException ignored) { /* boundary: the run is gone */ }
            }
        });
    }

    private static ObjectNode obj() {
        return JsonNodeFactory.instance.objectNode();
    }

    private static WebResponse ok(JsonNode n) {
        return WebResponse.ok(n);
    }

    private static JsonNode need(WebRequest r) {
        if (r.body() == null || !r.body().isObject()) throw new IllegalArgumentException("A JSON object body is needed");
        return r.body();
    }

    private static String text(JsonNode b, String field) {
        JsonNode n = b.path(field);
        return n.isMissingNode() || n.isNull() ? null : n.asText();
    }

    /** Engine errors (refused answer, not allowed, unknown run) become 4xx, not server errors. */
    private static void route(WebContext ctx, String method, String pattern, org.kendar.llm.harness.plugin.WebHandler h) {
        ctx.route(method, pattern, r -> {
            if (!engineOn(ctx.services())) return WebResponse.error(404, PluginSwitch.refusal(ENGINE));
            try {
                return h.handle(r);
            } catch (org.kendar.llm.harness.workflows.RunsDisabledException e) { // the kill switch
                return WebResponse.error(503, e.getMessage());
            } catch (IllegalArgumentException | IllegalStateException e) {
                return WebResponse.error(400, e.getMessage());
            } catch (RuntimeException e) { // boundary: plugin boundary: mapped to an HTTP status
                String m = String.valueOf(e.getMessage());
                return WebResponse.error(m.startsWith("Unknown run") ? 404 : m.contains("not allowed")
                        || m.contains("Only administrators") ? 403 : 400, m);
            }
        });
    }
}
