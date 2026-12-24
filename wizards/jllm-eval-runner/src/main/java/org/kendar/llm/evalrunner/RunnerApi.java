package org.kendar.llm.evalrunner;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.evalrunner.bench.Bench;
import org.kendar.llm.evalrunner.bench.BenchCatalog;
import org.kendar.llm.evalrunner.bench.CommandBuilder;
import org.kendar.llm.evalrunner.driver.Driver;
import org.kendar.llm.evalrunner.driver.Drivers;
import org.kendar.llm.evalrunner.job.JobFile;
import org.kendar.llm.evalrunner.report.Reports;
import org.kendar.llm.evalrunner.report.RunEntry;
import org.kendar.llm.evalrunner.job.JobManager;
import org.kendar.llm.evalrunner.store.EvalStore;
import org.kendar.llm.evalrunner.store.StoreImport;
import org.kendar.llm.evalrunner.store.StoreService;
import org.kendar.llm.evalrunner.store.StoredRun;

import java.io.UncheckedIOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The JSON API of the runner page. */
public final class RunnerApi {

    public record Response(int status, String body) {
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Map<String, String>>> MODELS = new TypeReference<>() {
    };
    private static final TypeReference<Map<String, String>> STRINGS = new TypeReference<>() {
    };

    private final Workspace workspace;
    private final BenchCatalog catalog;
    private final RunnerSettings settings;
    private final JobManager jobs;
    private final Checks checks;
    private final Map<String, String> baseEnv;
    private final Clock clock;

    public RunnerApi(Workspace workspace, BenchCatalog catalog, RunnerSettings settings, JobManager jobs,
                     Checks checks, Map<String, String> baseEnv, Clock clock) {
        this.workspace = workspace;
        this.catalog = catalog;
        this.settings = settings;
        this.jobs = jobs;
        this.checks = checks;
        this.baseEnv = Map.copyOf(baseEnv);
        this.clock = clock;
    }

    public Response handle(String method, String path, String query, String body) {
        try {
            return route(method, path, params(query), body);
        } catch (RunnerException e) {
            return error(e.status(), e.code(), e.getMessage());
        } catch (UncheckedIOException e) {
            return error(500, "io_error", e.getMessage());
        }
    }

    private Response route(String method, String path, Map<String, String> params, String body) {
        String endpoint = method + " " + path;
        switch (endpoint) {
            case "GET /api/health":
                return new Response(200, "{\"status\":\"ok\"}");
            case "GET /api/state":
                return ok(state());
            case "GET /api/env":
                return ok(env());
            case "PUT /api/env":
                settings.setEnvironment(parse(body, STRINGS));
                return ok(env());
            case "GET /api/models":
                return ok(presets());
            case "PUT /api/models":
                settings.setModels(parse(body, MODELS));
                return ok(presets());
            case "GET /api/active-preset":
                return ok(MAPPER.createObjectNode().put("name", activePreset()));
            case "PUT /api/active-preset": {
                String name = parse(body, STRINGS).get("name");
                if (name != null && !name.isBlank() && !allPresets().containsKey(name.strip())) {
                    throw RunnerException.badRequest("No preset named '" + name + "'");
                }
                settings.setActivePreset(name);
                return ok(MAPPER.createObjectNode().put("name", activePreset()));
            }
            case "GET /api/checks":
                return ok(MAPPER.valueToTree(checks.all(jobEnv())));
            case "POST /api/build-cli":
                return ok(MAPPER.valueToTree(buildCli()));
            case "GET /api/job":
                return ok(jobs.current() == null ? MAPPER.createObjectNode() : MAPPER.valueToTree(jobs.current()));
            case "POST /api/job/stop":
                return ok(MAPPER.valueToTree(jobs.stop()));
            case "GET /api/jobs":
                return ok(MAPPER.valueToTree(jobs.history()));
            case "GET /api/jobs/log":
                return ok(MAPPER.valueToTree(jobs.log(params.get("id"), parseLong(params.getOrDefault("from", "0")))));
            case "GET /api/reports/runs":
                return ok(reportRuns());
            case "GET /api/store":
                return ok(storeRuns());
            case "GET /api/files":
                return ok(MAPPER.createObjectNode().put("path", params.get("path"))
                        .put("text", workspace.readFile(params.get("path"))));
            case "GET /api/dir":
                return ok(MAPPER.valueToTree(workspace.list(params.get("path"))));
            default:
                break;
        }
        String[] parts = path.split("/");
        // /api/store/{eval}/rebuild, /api/store/{eval}/{id}/{action}
        if (parts.length >= 5 && "store".equals(parts[2])) {
            return store(method, parts, body);
        }
        // /api/results/{bench}/{stamp}/delete: GET what an unfinished run's delete removes, POST deletes it
        if (parts.length == 6 && "results".equals(parts[2]) && "delete".equals(parts[5])) {
            return deleteUnfinished(method, parts[3], parts[4]);
        }
        // /api/benches/{id}/{action}
        if (parts.length == 5 && "benches".equals(parts[2])) {
            Bench bench = catalog.get(parts[3]);
            switch (method + " " + parts[4]) {
                case "GET runs":
                    return ok(MAPPER.valueToTree(workspace.runs(bench)));
                case "POST command":
                    return ok(command(bench, values(bench, body)));
                case "POST start":
                    return ok(MAPPER.valueToTree(start(bench, values(bench, body))));
                default:
                    break;
            }
        }
        return error(404, "not_found", "No such endpoint");
    }

    /** The saved presets, over the {@code *.env} files of {@link Workspace#PRESET_DIR} (the file name without .env). */
    private Map<String, Map<String, String>> allPresets() {
        Map<String, Map<String, String>> out = new java.util.TreeMap<>(filePresets());
        out.putAll(settings.models());
        // thinking is mandatory: a saved configuration without a level gets high
        for (Map<String, String> values : out.values()) {
            for (String key : List.of("thinking", "TARGET_THINKING")) {
                if (values.get(key) == null || values.get(key).isBlank()) {
                    values.put(key, "high");
                }
            }
            if (values.containsKey("JUDGE_THINKING") || values.containsKey("JUDGE_MODEL")) {
                if (values.get("JUDGE_THINKING") == null || values.get("JUDGE_THINKING").isBlank()) {
                    values.put("JUDGE_THINKING", "high");
                }
            }
        }
        return out;
    }

    private Map<String, Map<String, String>> filePresets() {
        Map<String, Map<String, String>> out = new java.util.TreeMap<>();
        java.util.regex.Pattern line = java.util.regex.Pattern.compile("^\\s*([A-Za-z_][A-Za-z0-9_]*)=(.*)$");
        for (String file : workspace.presets()) {
            Map<String, String> values = new java.util.LinkedHashMap<>();
            for (String l : workspace.preset(file).split("\\R")) {
                java.util.regex.Matcher m = line.matcher(l);
                // a key in a preset file is never sent to the page
                if (m.matches() && !m.group(1).contains("API_KEY")) {
                    values.put(m.group(1), m.group(2).strip().replaceAll("^\"(.*)\"$|^'(.*)'$", "$1$2"));
                }
            }
            out.put(file.substring(0, file.length() - ".env".length()), values);
        }
        return out;
    }

    private String activePreset() {
        String name = settings.activePreset();
        return allPresets().containsKey(name) ? name : "";
    }

    /** {presets: name to values, files: the names that are only a file (read-only, copied when saved over)}. */
    private ObjectNode presets() {
        ObjectNode out = MAPPER.createObjectNode();
        out.set("presets", MAPPER.valueToTree(allPresets()));
        java.util.Set<String> saved = settings.models().keySet();
        out.set("files", MAPPER.valueToTree(filePresets().keySet().stream().filter(n -> !saved.contains(n)).toList()));
        return out;
    }

    private ObjectNode state() {
        ObjectNode out = MAPPER.createObjectNode();
        out.put("repo", workspace.root().toString());
        out.put("settingsFile", settings.file().toString());
        out.put("logDir", workspace.relative(workspace.logDir()));
        out.put("windows", Tools.WINDOWS);
        out.set("job", jobs.current() == null ? null : MAPPER.valueToTree(jobs.current()));
        ArrayNode benches = out.putArray("benches");
        for (Bench bench : catalog.all()) {
            ObjectNode node = MAPPER.valueToTree(bench);
            node.set("values", MAPPER.valueToTree(CommandBuilder.effective(bench, settings.values(bench.id()))));
            benches.add(node);
        }
        ArrayNode indexes = out.putArray("indexes");
        Workspace.INDEXES.stream().filter(workspace::exists).forEach(indexes::add);
        return out;
    }

    private ObjectNode env() {
        ObjectNode out = MAPPER.createObjectNode();
        out.set("plain", MAPPER.valueToTree(settings.plain()));
        out.set("secretsSet", MAPPER.valueToTree(settings.secretNames().stream().sorted().toList()));
        out.set("knownSecrets", MAPPER.valueToTree(RunnerSettings.KNOWN_SECRETS.stream().sorted().toList()));
        out.set("knownPlain", MAPPER.valueToTree(RunnerSettings.KNOWN_PLAIN.stream().sorted().toList()));
        ObjectNode inherited = out.putObject("inherited");
        for (String name : RunnerSettings.KNOWN_SECRETS) {
            inherited.put(name, baseEnv.containsKey(name));
        }
        for (String name : RunnerSettings.KNOWN_PLAIN) {
            inherited.put(name, baseEnv.containsKey(name));
        }
        return out;
    }

    private Map<String, String> values(Bench bench, String body) {
        Map<String, String> values = parse(body, STRINGS);
        Map<String, String> known = new LinkedHashMap<>();
        values.forEach((key, value) -> {
            if (bench.field(key) != null && value != null) {
                known.put(key, value);
            }
        });
        settings.saveValues(bench.id(), known);
        return known;
    }

    private ObjectNode command(Bench bench, Map<String, String> values) {
        Prepared prepared = prepare(bench, values);
        ObjectNode out = MAPPER.createObjectNode();
        out.put("display", prepared.job().display());
        out.put("resume", prepared.command().resume());
        out.set("keys", MAPPER.valueToTree(keys(bench)));
        return out;
    }

    /** Which key variables of the bench are set: in the runner, or in the environment it was started from. */
    private Map<String, String> keys(Bench bench) {
        Map<String, String> out = new LinkedHashMap<>();
        Map<String, String> session = settings.environment();
        for (String key : bench.keys()) {
            out.put(key, session.containsKey(key) ? "runner" : baseEnv.containsKey(key) ? "inherited" : "unset");
        }
        return out;
    }

    private JobManager.Info start(Bench bench, Map<String, String> values) {
        if (jobs.running()) {
            throw RunnerException.conflict("A job is running: stop it or wait for it to end. Only one evaluation runs at a time.");
        }
        Prepared prepared = prepare(bench, values);
        List<String> failed = new ArrayList<>();
        checks.only(bench.requires(), prepared.env()).values().stream()
                .filter(c -> !c.ok())
                .forEach(c -> failed.add(c.label() + ": " + c.detail()));
        if (!failed.isEmpty()) {
            throw RunnerException.conflict("Not ready: " + String.join("; ", failed));
        }
        return jobs.start(prepared.job(), prepared.env());
    }

    /** The checked command, the job file for the worker and the environment of the worker (keys only there). */
    private record Prepared(CommandBuilder.Command command, JobFile job, Map<String, String> env) {
    }

    private Prepared prepare(Bench bench, Map<String, String> values) {
        CommandBuilder.Command command = CommandBuilder.build(bench, values, workspace);
        Map<String, String> env = jobEnv();
        Driver.Plan plan = Drivers.get(bench.driver()).plan(bench, command,
                Driver.Context.of(workspace, env, clock));
        StringBuilder display = new StringBuilder();
        plan.extraEnv().forEach((name, value) -> display.append("# ").append(name).append('=').append(value).append('\n'));
        display.append(plan.display());
        JobFile job = new JobFile(null, "bench", bench.id(), bench.title(), display.toString(),
                workspace.root().toString(), workspace.resolve(bench.workdir()).toString(), command.values(), null, 0);
        return new Prepared(command, job, env);
    }

    private JobManager.Info buildCli() {
        Map<String, String> env = jobEnv();
        Path mvn = Tools.find("mvn", env).orElseThrow(() -> new RunnerException(409, "no_mvn", "mvn not found on the PATH"));
        List<String> argv = List.of(mvn.toString(), "-B", "-pl", "jllm-cli", "-am", "package", "-DskipTests");
        return jobs.start(new JobFile(null, "exec", "build-cli", "Build jllm-cli jar",
                "mvn -B -pl jllm-cli -am package -DskipTests", workspace.root().toString(), workspace.root().toString(),
                null, argv, 0), env);
    }

    /**
     * The environment of a job: the runner's own, then the variables of the Environment page. Maven gets the JDK the
     * runner runs on unless JAVA_HOME is set in the Environment page; Python output unbuffered.
     */
    Map<String, String> jobEnv() {
        Map<String, String> env = new HashMap<>(baseEnv);
        Map<String, String> session = settings.environment();
        if (!session.containsKey("JAVA_HOME")) {
            env.put("JAVA_HOME", Tools.javaHome().toString());
        }
        env.putAll(session);
        env.put("PYTHONUNBUFFERED", "1");
        env.put("PYTHONIOENCODING", "utf-8");
        return env;
    }

    /** The runs of {@code eval/results}: batches, scored, final, recorded. */
    private Response deleteUnfinished(String method, String bench, String stamp) {
        Reports reports = new Reports(workspace.resolve("eval/results"));
        try {
            if ("GET".equals(method)) {
                return ok(MAPPER.createObjectNode().put("bench", bench).put("stamp", stamp)
                        .set("files", MAPPER.valueToTree(reports.unfinishedFiles(bench, stamp))));
            }
            if (!"POST".equals(method)) {
                return error(404, "not_found", "No such endpoint");
            }
            if (jobs.running()) {
                throw RunnerException.conflict("A job is running: the results can be changed when it ends.");
            }
            reports.deleteUnfinished(bench, stamp);
            return ok(reportRuns());
        } catch (IllegalArgumentException e) {
            throw RunnerException.notFound(e.getMessage());
        } catch (IllegalStateException e) {
            throw RunnerException.conflict(e.getMessage());
        }
    }

    private ArrayNode reportRuns() {
        ArrayNode out = MAPPER.createArrayNode();
        for (RunEntry run : new Reports(workspace.resolve("eval/results")).findRuns()) {
            ObjectNode node = out.addObject().put("bench", run.bench()).put("harness", run.harness())
                    .put("stamp", run.stamp()).put("batched", run.batched()).put("batches", run.batches())
                    .put("scored", run.scored()).put("complete", run.complete()).put("final", run.isFinal())
                    .put("recorded", run.recorded());
            if (run.planned() != null) {
                node.put("planned", run.planned());
            }
            if (run.levels() != null) {
                node.put("levels", run.levels());
            }
        }
        return out;
    }

    /** The recorded runs of every eval, newest first, with what the page needs to act on them. */
    private ObjectNode storeRuns() {
        StoreService service = new StoreService(workspace.root());
        ObjectNode out = MAPPER.createObjectNode();
        out.put("running", jobs.running());
        ArrayNode evals = out.putArray("evals");
        for (String eval : EvalStore.EVALS) {
            ObjectNode e = evals.addObject().put("eval", eval)
                    .put("index", StoreService.DATA + "/" + eval + "/index.md")
                    .put("tasks", StoreService.DATA + "/" + eval + "/tasks.md");
            ArrayNode list = e.putArray("runs");
            List<StoredRun> runs = new ArrayList<>(service.store(eval).read().runs());
            runs.sort((a, b) -> b.id().compareTo(a.id()));
            for (StoredRun r : runs) {
                ObjectNode n = list.addObject().put("id", r.id()).put("date", r.date()).put("harness", r.harness())
                        .put("model", r.model()).put("thinking", r.thinkingLevel()).put("status", r.status()).put("label", r.label())
                        .put("passed", r.totals().passed()).put("tasks", r.totals().tasks())
                        .put("detail", r.detail()).put("rawPresent", StoreImport.rawPresent(workspace.root(), r));
                if ("harness-bench".equals(eval)) {
                    n.put("levels", r.levels());
                }
                if (r.totals().costUsd() != null) {
                    n.put("costUsd", r.totals().costUsd());
                }
                if (r.totals().tokens() != null) {
                    n.put("tokens", r.totals().tokens());
                }
                n.set("commits", MAPPER.valueToTree(r.commits()));
                if (r.note() != null) {
                    n.putObject("note").put("n", r.note().n()).put("text", r.note().text());
                }
                if (r.detail()) {
                    n.put("page", StoreService.DATA + "/" + eval + "/runs/" + r.id() + ".md");
                }
            }
        }
        return out;
    }

    /**
     * The changes of the store: detail flag, note, delete (plan, then delete), rebuild from the raw output. Refused while
     * a job runs: the job may be writing the store.
     */
    private Response store(String method, String[] parts, String body) {
        String eval = parts[3];
        if (!EvalStore.EVALS.contains(eval)) {
            throw RunnerException.notFound("No eval '" + eval + "'");
        }
        StoreService service = new StoreService(workspace.root());
        boolean write = "POST".equals(method);
        if (write && jobs.running()) {
            throw RunnerException.conflict("A job is running: the results can be changed when it ends.");
        }
        if (parts.length == 5 && "POST".equals(method) && "rebuild".equals(parts[4])) {
            return ok(MAPPER.valueToTree(service.rebuildAll(eval)));
        }
        if (parts.length != 6) {
            return error(404, "not_found", "No such endpoint");
        }
        String id = parts[4];
        if (!EvalStore.validId(id) || service.store(eval).run(id).isEmpty()) {
            throw RunnerException.notFound("No run '" + id + "' in " + eval);
        }
        Map<String, String> values = write ? parse(body, STRINGS) : Map.of();
        try {
            return storeAction(service, method + " " + parts[5], eval, id, values);
        } catch (IllegalArgumentException | IllegalStateException e) {
            throw RunnerException.badRequest(e.getMessage());
        }
    }

    private Response storeAction(StoreService service, String action, String eval, String id, Map<String, String> values) {
        switch (action) {
            case "POST detail":
                service.setDetail(eval, id, "true".equals(values.get("on")));
                return ok(storeRuns());
            case "POST note":
                service.setNote(eval, id, values.get("text"));
                return ok(storeRuns());
            case "GET delete":
                return ok(MAPPER.valueToTree(service.deletePlan(eval, id)));
            case "POST delete":
                return ok(MAPPER.valueToTree(service.delete(eval, id)));
            case "POST rebuild":
                if (service.rebuild(eval, id).isEmpty()) {
                    throw RunnerException.conflict("The raw output of " + id + " is not on this machine (or holds no result): nothing to rebuild from.");
                }
                return ok(storeRuns());
            default:
                return error(404, "not_found", "No such endpoint");
        }
    }


    private static Map<String, String> params(String query) {
        Map<String, String> out = new HashMap<>();
        if (query == null || query.isEmpty()) {
            return out;
        }
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            String key = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
            String value = eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            out.put(key, value);
        }
        return out;
    }

    private static long parseLong(String value) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw RunnerException.badRequest("Invalid number " + value);
        }
    }

    private static <T> T parse(String body, TypeReference<T> type) {
        try {
            T value = MAPPER.readValue(body == null || body.isBlank() ? "{}" : body, type);
            if (value == null) {
                throw RunnerException.badRequest("A JSON object is required");
            }
            return value;
        } catch (JsonProcessingException e) {
            throw RunnerException.badRequest("Invalid request body: " + e.getOriginalMessage());
        }
    }

    private static Response ok(JsonNode body) {
        return new Response(200, body.toString());
    }

    private static Response error(int status, String code, String message) {
        ObjectNode out = MAPPER.createObjectNode();
        out.put("error", code);
        out.put("message", message == null ? "" : message);
        return new Response(status, out.toString());
    }
}
