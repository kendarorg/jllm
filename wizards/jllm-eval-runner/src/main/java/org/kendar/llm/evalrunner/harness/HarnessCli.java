package org.kendar.llm.evalrunner.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.evalrunner.agent.AgentRun;
import org.kendar.llm.evalrunner.agent.Agents;
import org.kendar.llm.evalrunner.agent.ModelProxy;
import org.kendar.llm.evalrunner.agent.Tuning;
import org.kendar.llm.evalrunner.docker.ContainerError;
import org.kendar.llm.evalrunner.docker.DockerCli;
import org.kendar.llm.evalrunner.docker.Downloads;
import org.kendar.llm.evalrunner.docker.Jre;
import org.kendar.llm.evalrunner.job.Cleanups;
import org.kendar.llm.evalrunner.job.JobManager;
import org.kendar.llm.evalrunner.report.PyFmt;
import org.kendar.llm.evalrunner.report.PyJson;
import org.kendar.llm.evalrunner.report.RunInfo;
import org.kendar.llm.evalrunner.report.RunReport;
import org.kendar.llm.evalrunner.report.TaskRow;
import org.kendar.llm.evalrunner.run.JllmResult;
import org.kendar.llm.evalrunner.run.Limits;
import org.kendar.llm.evalrunner.run.ReportJson;
import org.kendar.llm.evalrunner.run.RunBudget;
import org.kendar.llm.evalrunner.run.RunEnv;
import org.kendar.llm.evalrunner.swe.Profile;
import org.kendar.llm.evalrunner.swe.SweRunner;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * {@code jllm-harness-bench}: one harness-bench run of the tasks given by {@code --id} or the first {@code --limit} of the
 * levels of {@code --level} ({@link Levels}, repeatable; {@code base} when absent):
 * each trial in its own agent container, then upstream's grader image on the final workspace. Runs inside the job
 * worker; the docker daemon is the {@code DOCKER_HOST} of the step's environment. The selection, the batches of a large
 * run and the cost estimate are the driver's.
 * <p>{@code run.json} of the run folder: {@code spec}, {@code units} ([trial, task]), {@code rows} and the {@code report}
 * object, rewritten after every trial. Exit codes: 0 ok; 1 failed (a task not scored); 2 bad options; 3 trials left
 * unfinished; 75 provider usage limit or quota (resume later); 130 interrupted.
 */
public final class HarnessCli implements JobManager.Step {

    public static final String NAME = "jllm-harness-bench";
    public static final String BENCH = "harness-bench";
    static final int EXIT_OK = 0;
    static final int EXIT_FAILED = 1;
    static final int EXIT_BAD = 2;
    static final int EXIT_UNFINISHED = 3;
    static final int EXIT_USAGE_LIMIT = 75;
    static final int EXIT_INTERRUPTED = 130;
    static final int DEFAULT_MAX_TURNS = Tuning.DEFAULT_MAX_TURNS;
    static final String DEFAULT_THINKING = Tuning.DEFAULT_THINKING;
    static final int DEFAULT_MAX_OUTPUT = Tuning.DEFAULT_MAX_OUTPUT;
    static final int DEFAULT_CONTEXT = Tuning.DEFAULT_CONTEXT;
    static final double DEFAULT_TEMPERATURE = Tuning.DEFAULT_TEMPERATURE;
    static final int DEFAULT_TIMEOUT_CAP = 7200;
    static final int DEFAULT_TRIALS = 1;
    static final int DEFAULT_WORKERS = 2;
    static final int DEFAULT_SCORE_WORKERS = 2;
    /** Options that fix the result of a run: a resume may repeat them but not change them (value kept in the spec). */
    static final List<String> RESUME_FIXED = List.of("trials", "agent", "agent_version", "net", "network", "system_prompt_file", "domain", "provider", "model", "base_url",
            "thinking", "max_turns", "max_output", "context", "temperature", "max_model_len", "model_version", "reasoning_parser",
            "server_thinking", "timeout", "memory", "cpus", "xmx", "max_task_cost", "max_run_cost");
    static final List<String> AGENTS = AgentRun.AGENTS;
    static final List<String> THINKING = Tuning.THINKING_LEVELS;
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    private static final DateTimeFormatter ISO_SECONDS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

    /** An end of the run with its exit code (the message is logged). */
    static final class Exit extends RuntimeException {
        final int code;

        Exit(int code, String message) {
            super(message);
            this.code = code;
        }
    }

    /** One (trial, task) of a run. */
    record Unit(int trial, String taskId) {
    }

    /** The parsed options (null: not given). */
    static final class Options {
        List<String> levels = new ArrayList<>();
        List<String> ids = new ArrayList<>();
        Integer limit;
        Integer trials;
        Path upstream;
        String runId;
        String resume;
        boolean fake;
        boolean reference;
        Integer maxOutput;
        Integer context;
        Double temperature;
        Integer maxModelLen;
        String modelVersion;
        String reasoningParser;
        String serverThinking;
        String agent;
        String agentVersion;
        String net;
        String network;
        List<String> keyEnv = new ArrayList<>();
        String systemPromptFile;
        String domain;
        String provider;
        String model;
        String baseUrl;
        String thinking;
        Integer maxTurns;
        Integer timeout;
        Double maxTaskCost;
        Double maxRunCost;
        Integer workers;
        Integer scoreWorkers;
        String memory;
        Double cpus;
        String xmx;

        /** The value of a {@link #RESUME_FIXED} option. */
        Object fixed(String name) {
            return switch (name) {
                case "trials" -> trials;
                case "agent" -> agent;
                case "agent_version" -> agentVersion;
                case "net" -> net;
                case "network" -> network;
                case "domain" -> domain;
                case "system_prompt_file" -> systemPromptFile == null ? null : Path.of(systemPromptFile).toAbsolutePath().normalize().toString();
                case "provider" -> provider;
                case "model" -> model;
                case "base_url" -> baseUrl;
                case "thinking" -> thinking;
                case "max_turns" -> maxTurns;
                case "max_output" -> maxOutput;
                case "context" -> context;
                case "temperature" -> temperature;
                case "max_model_len" -> maxModelLen;
                case "model_version" -> modelVersion;
                case "reasoning_parser" -> reasoningParser;
                case "server_thinking" -> serverThinking;
                case "timeout" -> timeout;
                case "memory" -> memory;
                case "cpus" -> cpus;
                case "xmx" -> xmx;
                case "max_task_cost" -> maxTaskCost;
                case "max_run_cost" -> maxRunCost;
                default -> throw new IllegalArgumentException(name);
            };
        }
    }

    /** What the trials of a run share: the caps, the stop flag, the usage-limit hits. */
    static final class Shared {
        final RunBudget budget;
        final AtomicBoolean stop = new AtomicBoolean();
        final List<String> usage = Collections.synchronizedList(new ArrayList<>());

        Shared(RunBudget budget) {
            this.budget = budget;
        }
    }

    /** One run: its spec, the trial environment, the tasks, the workers, the run info fields. */
    record Ctx(ObjectNode spec, Trial.Env env, Map<String, Task> tasks, int workers, Shared shared, String model, String harness,
               ObjectNode params,
               boolean capped) {
    }

    private final Path repo;
    private final Path results;
    private final Function<Map<String, String>, DockerCli> dockers;
    private final Trial.Runner runner;

    /** {@code repo}: the jllm checkout (results under {@code eval/results}). */
    public HarnessCli(Path repo) {
        this(repo, repo.resolve("eval").resolve("results"), DockerCli::of, Trial::run);
    }

    HarnessCli(Path repo, Path results, Function<Map<String, String>, DockerCli> dockers, Trial.Runner runner) {
        this.repo = repo;
        this.results = results;
        this.dockers = dockers;
        this.runner = runner;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public int run(JobManager.JobContext job, List<String> args, Map<String, String> env) throws Exception {
        try {
            return main(parse(args), env, job::log);
        } catch (Exit e) {
            if (e.getMessage() != null) {
                job.log(e.getMessage());
            }
            return e.code;
        }
    }

    // ---- options

    static Options parse(List<String> args) {
        Options o = new Options();
        for (int i = 0; i < args.size(); i++) {
            String a = args.get(i);
            String name = a;
            String inline = null;
            int eq = a.indexOf('=');
            if (a.startsWith("--") && eq > 0) {
                name = a.substring(0, eq);
                inline = a.substring(eq + 1);
            }
            if ("--fake".equals(name)) {
                o.fake = true;
                continue;
            }
            if ("--reference".equals(name)) {
                o.reference = true;
                continue;
            }
            String v;
            if (inline != null) {
                v = inline;
            } else if (i + 1 < args.size()) {
                v = args.get(++i);
            } else {
                throw new Exit(EXIT_BAD, "error: argument " + name + ": expected one argument");
            }
            set(o, name, v);
        }
        return o;
    }

    private static void set(Options o, String name, String v) {
        try {
            switch (name) {
                case "--level" -> o.levels.add(v);
                case "--id" -> o.ids.add(v);
                case "--limit" -> o.limit = Integer.valueOf(v);
                case "--trials" -> o.trials = Integer.valueOf(v);
                case "--upstream" -> o.upstream = Path.of(v);
                case "--run-id" -> o.runId = v;
                case "--resume" -> o.resume = v;
                case "--agent" -> o.agent = choice(name, v, AGENTS);
                case "--agent-version" -> o.agentVersion = v;
                case "--net" -> o.net = choice(name, v, List.of("closed", "open"));
                case "--network" -> o.network = v;
                case "--key-env" -> o.keyEnv.add(v);
                case "--system-prompt-file" -> o.systemPromptFile = v;
                case "--domain" -> o.domain = v;
                case "--provider" -> o.provider = v;
                case "--model" -> o.model = v;
                case "--base-url" -> o.baseUrl = v;
                case "--thinking" -> o.thinking = choice(name, v, THINKING);
                case "--max-turns" -> o.maxTurns = Integer.valueOf(v);
                case "--max-output" -> o.maxOutput = Integer.valueOf(v);
                case "--context" -> o.context = Integer.valueOf(v);
                case "--temperature" -> o.temperature = Double.valueOf(v);
                case "--max-model-len" -> o.maxModelLen = Integer.valueOf(v);
                case "--model-version" -> o.modelVersion = v;
                case "--reasoning-parser" -> o.reasoningParser = v;
                case "--server-thinking" -> o.serverThinking = choice(name, v, List.of("on", "off"));
                case "--timeout" -> o.timeout = Integer.valueOf(v);
                case "--max-task-cost" -> o.maxTaskCost = Double.valueOf(v);
                case "--max-run-cost" -> o.maxRunCost = Double.valueOf(v);
                case "--workers" -> o.workers = Integer.valueOf(v);
                case "--score-workers" -> o.scoreWorkers = Integer.valueOf(v);
                case "--memory" -> o.memory = v;
                case "--cpus" -> o.cpus = Double.valueOf(v);
                case "--xmx" -> o.xmx = v;
                default -> throw new Exit(EXIT_BAD, "error: unrecognized arguments: " + name);
            }
        } catch (NumberFormatException e) {
            throw new Exit(EXIT_BAD, "error: argument " + name + ": invalid value: '" + v + "'");
        }
    }

    private static String choice(String name, String v, List<String> choices) {
        if (!choices.contains(v)) {
            throw new Exit(EXIT_BAD, "error: argument " + name + ": invalid choice: '" + v + "' (choose from " + String.join(", ", choices) + ")");
        }
        return v;
    }

    // ---- the spec of a run

    static List<Unit> allUnits(JsonNode spec) {
        List<Unit> out = new ArrayList<>();
        for (int t = 1; t <= spec.path("trials").asInt(); t++) {
            for (JsonNode id : spec.path("task_ids")) {
                out.add(new Unit(t, id.asText()));
            }
        }
        return out;
    }

    private static boolean sameValue(Object given, JsonNode saved) {
        if (saved == null || saved.isNull()) {
            return false;
        }
        if (given instanceof Number n) {
            return saved.isNumber() && n.doubleValue() == saved.asDouble();
        }
        return saved.isTextual() && given.equals(saved.textValue());
    }

    /** The options of a resume that differ from the run's spec. */
    static List<String> resumeConflicts(Options a, JsonNode spec) {
        List<String> bad = new ArrayList<>();
        for (String k : RESUME_FIXED) {
            Object given = a.fixed(k);
            if (given != null && !sameValue(given, spec.get(k))) {
                bad.add("--" + k.replace('_', '-'));
            }
        }
        if (a.fake && !spec.path("fake").asBoolean(false)) {
            bad.add("--fake");
        }
        if (a.reference && !spec.path("reference").asBoolean(false)) {
            bad.add("--reference");
        }
        String prompt = str(spec.get("system_prompt_file"));
        if (prompt != null) {
            Path p = Path.of(prompt);
            try {
                if (!Files.isRegularFile(p) || !Profile.sha256(p).equals(str(spec.get("system_prompt_sha256")))) {
                    bad.add("the system prompt file " + p + " changed or is missing since the run started");
                }
            } catch (IOException e) {
                bad.add("the system prompt file " + p + ": " + e.getMessage());
            }
        }
        if (!a.levels.isEmpty() && !levelsOf(a).equals(Levels.ofSpec(spec))) {
            bad.add("--level (the run has " + Levels.label(Levels.ofSpec(spec)) + ")");
        }
        List<String> ids = new ArrayList<>();
        spec.path("task_ids").forEach(x -> ids.add(x.asText()));
        if (!a.ids.isEmpty() && !a.ids.equals(ids)) {
            bad.add("--id");
        }
        if (a.limit != null && a.limit != ids.size()) {
            bad.add("--limit");
        }
        return bad;
    }

    static int trialsOf(Options a) {
        if (a.fake || a.reference) {
            if (a.trials != null && a.trials != 1) {
                throw new Exit(EXIT_BAD, "ERROR: fake and reference runs have one trial: they are deterministic");
            }
            return 1;
        }
        if (a.trials != null && a.trials < 1) {
            throw new Exit(EXIT_BAD, "ERROR: --trials must be at least 1");
        }
        return a.trials == null ? DEFAULT_TRIALS : a.trials;
    }

    /** The levels of --level, in their order ({@link Levels#of}). */
    static List<String> levelsOf(Options a) {
        try {
            return Levels.of(a.levels);
        } catch (IllegalArgumentException e) {
            throw new Exit(EXIT_BAD, "ERROR: " + e.getMessage());
        }
    }

    /** The spec of a new run: the tasks of --id, or the first --limit of the levels (one of them is required). */
    static ObjectNode newSpec(Options a, List<Task> catalog) {
        List<String> levels = levelsOf(a);
        if (!a.ids.isEmpty() == (a.limit != null)) {
            throw new Exit(EXIT_BAD, "ERROR: give --id or --limit (the eval runner lists and batches larger selections)");
        }
        if (a.limit != null && a.limit < 1) {
            throw new Exit(EXIT_BAD, "ERROR: --limit must be at least 1");
        }
        int trials = trialsOf(a);
        List<Task> chosen;
        try {
            chosen = Catalog.select(catalog, levels, a.domain, a.ids, a.limit);
        } catch (IllegalArgumentException e) {
            throw new Exit(EXIT_BAD, "ERROR: " + e.getMessage());
        }
        if (chosen.isEmpty()) {
            throw new Exit(EXIT_BAD, "ERROR: no task in " + Levels.label(levels));
        }
        ObjectNode s = JsonNodeFactory.instance.objectNode();
        levels.forEach(s.putArray("levels")::add);
        ArrayNode ids = s.putArray("task_ids");
        chosen.forEach(t -> ids.add(t.taskId()));
        s.put("trials", trials);
        String agent = a.agent != null && !a.agent.isEmpty() ? a.agent : "jllm";
        s.put("agent", agent);
        s.put("agent_version", a.agentVersion != null && !a.agentVersion.isEmpty() ? a.agentVersion
                : "opencode".equals(agent) ? Agents.DEFAULT_OPENCODE_VERSION : "mini".equals(agent) ? Agents.DEFAULT_MINI_VERSION : null);
        s.put("domain", a.domain != null && !a.domain.isBlank() ? a.domain : null);
        s.put("net", a.net != null ? a.net : "closed");
        s.put("network", a.network);
        a.keyEnv.forEach(s.putArray("key_env")::add);
        if (a.systemPromptFile != null && !a.systemPromptFile.isEmpty()) {
            Path file = Path.of(a.systemPromptFile).toAbsolutePath().normalize();
            if (!Files.isRegularFile(file)) {
                throw new Exit(EXIT_BAD, "ERROR: no system prompt file " + file);
            }
            s.put("system_prompt_file", file.toString());
            try {
                s.put("system_prompt_sha256", Profile.sha256(file));
            } catch (IOException e) {
                throw new Exit(EXIT_BAD, "ERROR: " + e.getMessage());
            }
        } else {
            s.putNull("system_prompt_file");
            s.putNull("system_prompt_sha256");
        }
        boolean noModel = a.fake || a.reference;
        s.put("provider", noModel ? null : a.provider);
        s.put("model", noModel ? null : a.model);
        s.put("base_url", a.baseUrl);
        s.put("thinking", a.thinking != null ? a.thinking : DEFAULT_THINKING);
        s.put("max_turns", a.maxTurns == null ? DEFAULT_MAX_TURNS : a.maxTurns);
        int context = a.context == null ? DEFAULT_CONTEXT : a.context;
        s.put("max_output", a.maxOutput == null ? DEFAULT_MAX_OUTPUT : a.maxOutput);
        s.put("context", context);
        s.put("temperature", a.temperature == null ? DEFAULT_TEMPERATURE : a.temperature);
        s.put("max_model_len", a.maxModelLen == null ? context : a.maxModelLen);
        s.put("model_version", a.modelVersion != null ? a.modelVersion : "unknown");
        s.put("reasoning_parser", a.reasoningParser != null ? a.reasoningParser : "unknown");
        s.put("server_thinking", a.serverThinking != null ? a.serverThinking : "unknown");
        s.put("timeout", a.timeout);
        s.put("memory", a.memory != null && !a.memory.isEmpty() ? a.memory : "4g");
        s.put("cpus", a.cpus == null ? 2.0 : a.cpus);
        s.put("xmx", a.xmx != null && !a.xmx.isEmpty() ? a.xmx : "1g");
        s.put("max_task_cost", a.maxTaskCost);
        s.put("max_run_cost", a.maxRunCost);
        s.put("fake", a.fake);
        s.put("reference", a.reference);
        return s;
    }

    static int exitCode(boolean usage, int unfinished, List<TaskRow> rows) {
        if (usage) {
            return EXIT_USAGE_LIMIT;
        }
        if (unfinished != 0) {
            return EXIT_UNFINISHED;
        }
        return rows.stream().anyMatch(r -> r.passed() == null) ? EXIT_FAILED : EXIT_OK;
    }

    /**
     * The row of a trial: duration timed by the runner; tokens, thinking and calls from the model proxy when there is one,
     * with the harness's own token figures kept beside them.
     */
    static TaskRow rowOf(Trial.Result r, int trial, JllmResult measured, String level) {
        JllmResult.Usage u = measured.usage();
        JllmResult.Usage own = r.cli().usage();
        JsonNode p = r.proxy();
        long thinking = 0;
        String source = null;
        long calls = 0;
        long withUsage = 0;
        if (p != null) {
            thinking = p.path("thinking").asLong(0);
            calls = p.path("calls").asLong(0);
            withUsage = p.path("calls_with_usage").asLong(0);
            for (String s : List.of("estimated", "counted", "reported")) {
                if (source == null && p.path("sources").path(s).asLong(0) > 0) {
                    source = s;
                }
            }
        }
        return new TaskRow(r.taskId(), r.passed(), r.error() == null ? measured.outcome() : "infrastructure_error", measured.turns(),
                measured.costUsd(), measured.durationMs(), List.of(), r.error() != null ? r.error() : measured.error(), trial,
                measured.deniedCount(), null, null, u.input(), u.output(), u.cacheRead(), u.cacheCreation(), thinking, source,
                calls, withUsage, new TaskRow.HarnessUsage(own.input(), own.output(), own.thinking(), own.cacheRead(), own.cacheCreation()),
                level);
    }

    /** The agent's result with what the runner measured itself ({@link AgentRun#measured}). */
    static JllmResult measured(Trial.Result r, Map<String, Double> pricing) {
        return AgentRun.measured(r.cli(), r.agentMs(), r.proxy(), pricing);
    }

    private static Double dbl(JsonNode v) {
        return v == null || v.isNull() ? null : v.asDouble();
    }

    private static String str(JsonNode v) {
        return v == null || v.isNull() ? null : v.asText();
    }

    // ---- the run

    int main(Options a, Map<String, String> env, Consumer<String> log) throws Exception {
        Path upstream;
        List<Task> catalog;
        try {
            upstream = a.upstream != null ? a.upstream : Upstream.ensure(repo, env, log);
            catalog = Catalog.load(upstream);
        } catch (IOException | RuntimeException e) {
            throw new Exit(EXIT_BAD, "ERROR: " + e.getMessage());
        }
        Path bench = results.resolve(BENCH);
        ObjectNode spec;
        String runId;
        if (a.resume != null) {
            runId = a.resume;
            Path saved = bench.resolve(runId).resolve("run.json");
            if (!Files.isRegularFile(saved)) {
                throw new Exit(EXIT_BAD, "ERROR: no run to resume: " + saved);
            }
            JsonNode savedRun = PyJson.read(saved);
            if (savedRun.has("batches")) {
                throw new Exit(EXIT_BAD, "ERROR: " + runId + " is the plan of a batched run: resume it from the eval runner");
            }
            spec = (ObjectNode) savedRun.get("spec");
            List<String> bad = resumeConflicts(a, spec);
            if (!bad.isEmpty()) {
                throw new Exit(EXIT_BAD, "ERROR: a resume keeps the original parameters; differing: " + String.join("; ", bad));
            }
        } else {
            if (!a.fake && !a.reference && (a.provider == null || a.provider.isEmpty() || a.model == null || a.model.isEmpty())) {
                throw new Exit(EXIT_BAD, "ERROR: --provider and --model are required (there is no default model)");
            }
            spec = newSpec(a, catalog);
            runId = a.runId != null ? a.runId : STAMP.format(LocalDateTime.now());
        }
        boolean reference = spec.path("reference").asBoolean(false);
        boolean fake = spec.path("fake").asBoolean(false);
        String provider = str(spec.get("provider"));
        if (!fake && !reference) {
            try {
                ModelProxy.upstream(provider, str(spec.get("base_url")));
            } catch (IllegalArgumentException e) {
                throw new Exit(EXIT_BAD, "ERROR: " + e.getMessage());
            }
        }
        List<String> extraKeys = new ArrayList<>();
        spec.path("key_env").forEach(k -> extraKeys.add(k.asText()));
        List<String> keyNames = fake || reference ? List.of() : SweRunner.keyEnvNames(provider, extraKeys);
        String net = spec.path("net").asText("closed");
        String network = str(spec.get("network"));
        boolean noModel = fake || reference;
        if (!noModel && "closed".equals(net) && (network == null || network.isEmpty())) {
            throw new Exit(EXIT_BAD, "ERROR: a closed-network run with a real model needs --network: an internal docker network "
                    + "where only the model endpoint is reachable (or --net open)");
        }
        Map<String, String> keys = new LinkedHashMap<>();
        keyNames.forEach(n -> {
            if (env.containsKey(n)) {
                keys.put(n, env.get(n));
            }
        });
        if (!keyNames.isEmpty() && keys.isEmpty()) {
            throw new Exit(EXIT_BAD, "ERROR: set " + keyNames.get(0) + " in the environment");
        }
        if (a.workers != null && a.workers < 1) {
            throw new Exit(EXIT_BAD, "ERROR: --workers must be at least 1");
        }
        int workers = a.workers != null && a.workers != 0 ? a.workers : DEFAULT_WORKERS;
        DockerCli docker;
        int proposal;
        try {
            docker = dockers.apply(env);
            DockerCli.DaemonInfo info = docker.connect();
            proposal = DockerCli.proposeWorkers(info.ncpu(), info.memTotal());
            if (!noModel && "closed".equals(net)) {
                docker.checkInternalNetwork(network);
            } else if (network != null && !network.isEmpty()) {
                docker.checkNetworkExists(network);
            }
        } catch (ContainerError e) {
            throw new Exit(EXIT_BAD, "ERROR: " + e.getMessage());
        }
        int scoreWorkers = a.scoreWorkers != null && a.scoreWorkers != 0 ? a.scoreWorkers : Math.min(DEFAULT_SCORE_WORKERS, proposal);
        String agent = reference ? "reference" : spec.path("agent").asText("jllm");
        String model = reference ? "reference" : fake ? "fake" : provider + "/" + str(spec.get("model"));
        Map<String, Double> pricing = RunEnv.pricing(env);
        int tasks = spec.path("task_ids").size();
        int trials = spec.path("trials").asInt();
        log.accept("run " + runId + (a.resume != null ? " (resume)" : "") + ": " + tasks + " task(s) x " + trials + " trial(s), model "
                + model + ", " + workers + " worker(s), " + scoreWorkers + " score worker(s)");

        Trial.Env trialEnv;
        String agentSha = null;
        String commit;
        try {
            Path cache = results.resolve("_cache");
            Path jar = "jllm".equals(agent) ? RunEnv.findJar(repo, env) : null;
            String version = str(spec.get("agent_version"));
            String agentImage = reference ? null : Images.ensureAgent(docker, log);
            Path opencode = null;
            Path miniBundle = null;
            if ("opencode".equals(agent)) {
                opencode = Agents.ensureOpencode(cache, version == null ? Agents.DEFAULT_OPENCODE_VERSION : version);
                agentSha = Downloads.sha256(opencode);
            } else if ("mini".equals(agent)) {
                miniBundle = Agents.ensureMiniBundle(cache, version == null ? Agents.DEFAULT_MINI_VERSION : version, docker, agentImage, log);
                agentSha = Downloads.sha256(miniBundle);
            }
            commit = Upstream.commit(upstream, env);
            Jre jre = "jllm".equals(agent) ? Jre.ensure(cache) : null;
            String graderImage = Images.ensureGrader(docker, upstream, commit, log);
            JsonNode timeout = spec.get("timeout");
            AgentRun.Setup setup = new AgentRun.Setup(agent, jar, repo.resolve("eval").resolve("jllm-harness-bench").resolve("settings.json"),
                    jre, opencode, keys, provider, str(spec.get("model")), str(spec.get("base_url")), tuning(spec),
                    spec.path("xmx").asText("1g"), fake, pricing,
                    str(spec.get("system_prompt_file")) == null ? null : Path.of(str(spec.get("system_prompt_file"))));
            trialEnv = new Trial.Env(docker, setup, agentImage, graderImage, timeout == null || timeout.isNull() ? null : timeout.asInt(),
                    spec.path("memory").asText("4g"), spec.path("cpus").asDouble(2.0), reference, runId.replace(":", "-"),
                    noModel ? null : "open".equals(net) && (network == null || network.isEmpty()) ? "bridge" : network,
                    miniBundle, new Semaphore(scoreWorkers));
        } catch (IOException | ContainerError e) {
            throw new Exit(EXIT_FAILED, "ERROR: " + e.getMessage());
        }

        JsonNode timeout = spec.get("timeout");
        ObjectNode params = JsonNodeFactory.instance.objectNode();
        params.put("upstream", commit);
        params.put("levels", Levels.label(Levels.ofSpec(spec)));
        Tuning tuning = tuning(spec);
        params.put("max_turns", tuning.maxTurns());
        params.put("thinking", tuning.thinking());
        params.put("max_output", tuning.maxOutput());
        params.put("context", tuning.context());
        params.put("temperature", tuning.temperature());
        ObjectNode server = params.putObject("server");
        server.put("model_version", spec.path("model_version").asText("unknown"));
        server.put("reasoning_parser", spec.path("reasoning_parser").asText("unknown"));
        server.put("thinking_default", spec.path("server_thinking").asText("unknown"));
        server.put("max_model_len", tuning.maxModelLen());
        if (timeout == null || timeout.isNull() || timeout.asInt() == 0) {
            params.put("timeout", "task");
        } else {
            params.put("timeout", timeout.asInt());
        }
        params.put("workers", workers);
        params.put("score_workers", scoreWorkers);
        params.put("memory", spec.path("memory").asText());
        params.put("cpus", spec.path("cpus").asDouble());
        params.put("xmx", spec.path("xmx").asText());
        params.put("network", noModel ? null : "open".equals(net) ? "open (internet reachable, not isolated)" : "model-endpoint-only");
        params.put("isolated", noModel || "closed".equals(net));
        params.put("agent", agent);
        if (str(spec.get("system_prompt_file")) != null) {
            params.put("system_prompt_file", str(spec.get("system_prompt_file")));
            params.put("system_prompt_sha256", str(spec.get("system_prompt_sha256")));
        }
        params.put("web", "off");
        if (agentSha != null) {
            params.put("agent_version", str(spec.get("agent_version")));
            params.put("agent_sha256", agentSha);
        }
        Double maxTask = dbl(spec.get("max_task_cost"));
        Double maxRun = dbl(spec.get("max_run_cost"));
        int timeoutCap = timeout == null || timeout.isNull() || timeout.asInt() == 0 ? DEFAULT_TIMEOUT_CAP : timeout.asInt();
        Map<String, Task> byId = new HashMap<>();
        catalog.forEach(t -> byId.put(t.taskId(), t));
        Ctx ctx = new Ctx(spec, trialEnv, byId, workers,
                new Shared(new RunBudget(new Limits(spec.path("max_turns").asInt(), timeoutCap,
                        maxTask == null || maxTask == 0 ? null : maxTask, maxRun == null || maxRun == 0 ? null : maxRun))),
                model, agent, params, (maxTask != null && maxTask != 0) || (maxRun != null && maxRun != 0));
        long t0 = System.nanoTime();
        Leaf leaf;
        try (Cleanups.Registration containers = Cleanups.register(() -> Trial.removeActive(docker))) {
            leaf = runLeaf(ctx, runId, allUnits(spec), RunEnv.gitCommit(repo, env), log);
        } catch (InterruptedException e) {
            ctx.shared().stop.set(true);
            Trial.removeActive(docker);
            log.accept("interrupted. Resume with: jllm-harness-bench --resume " + runId);
            return EXIT_INTERRUPTED;
        }
        log.accept("duration " + (System.nanoTime() - t0) / 1_000_000_000L + " s");
        if (!ctx.shared().usage.isEmpty()) {
            log.accept("usage limit or quota reached at " + String.join(", ", ctx.shared().usage) + "; run stopped");
        }
        if (leaf.unfinished() != 0) {
            log.accept("run is incomplete (" + leaf.unfinished() + " unfinished). Resume with: jllm-harness-bench --resume " + runId);
        }
        return exitCode(!ctx.shared().usage.isEmpty(), leaf.unfinished(), leaf.rows());
    }

    static Tuning tuning(JsonNode spec) {
        int context = spec.path("context").asInt(DEFAULT_CONTEXT);
        return new Tuning(spec.path("max_turns").asInt(DEFAULT_MAX_TURNS), spec.path("thinking").asText(DEFAULT_THINKING),
                spec.path("max_output").asInt(DEFAULT_MAX_OUTPUT), context, spec.path("temperature").asDouble(DEFAULT_TEMPERATURE),
                spec.path("max_model_len").asInt(context));
    }

    /** The rows of a run and how many of its units have none. */
    record Leaf(List<TaskRow> rows, int unfinished) {
    }

    /**
     * One run folder: the units not yet recorded, one row per unit. {@code run.json} holds the spec, the units, the rows
     * and the {@code report} (raw data the eval runner renders), rewritten after every row.
     */
    Leaf runLeaf(Ctx ctx, String runId, List<Unit> units, String commit, Consumer<String> log) throws IOException, InterruptedException {
        Path runDir = results.resolve(BENCH).resolve(runId);
        Path path = runDir.resolve("run.json");
        JsonNode saved = Files.isRegularFile(path) ? PyJson.read(path) : JsonNodeFactory.instance.objectNode();
        List<TaskRow> rows = new ArrayList<>(RunReport.parse(JsonNodeFactory.instance.objectNode().set("rows", saved.path("rows"))).rows());
        Set<Unit> done = new HashSet<>();
        rows.forEach(r -> done.add(new Unit((int) r.trial(), r.taskId())));
        List<Unit> todo = units.stream().filter(u -> !done.contains(u)).toList();
        Object lock = new Object();
        long started = System.nanoTime();
        String savedDate = saved.path("report").path("date").asText("");
        String date = savedDate.isEmpty() ? ISO_SECONDS.format(LocalDateTime.now()) : savedDate; // a resume keeps the start
        log.accept(runId + ": " + todo.size() + " of " + units.size() + " trial(s) to run, " + ctx.workers() + " worker(s)");
        Set<String> taskIds = new LinkedHashSet<>();
        units.forEach(u -> taskIds.add(u.taskId()));

        Runnable save = () -> {
            Set<Unit> recorded = new HashSet<>();
            rows.forEach(r -> recorded.add(new Unit((int) r.trial(), r.taskId())));
            long unfinished = units.stream().filter(u -> !recorded.contains(u)).count();
            ObjectNode params = ctx.params().deepCopy();
            params.put("tasks", taskIds.size());
            params.put("trials", ctx.spec().path("trials").asInt());
            RunInfo info = new RunInfo(BENCH, runId, date, ctx.model(), ctx.harness(), commit, params, "Passed", unfinished, ctx.capped(),
                    ctx.spec().path("fake").asBoolean(false) || ctx.spec().path("reference").asBoolean(false), (System.nanoTime() - started) / 1_000_000_000L);
            ObjectNode o = JsonNodeFactory.instance.objectNode();
            o.set("spec", ctx.spec());
            ArrayNode us = o.putArray("units");
            units.forEach(u -> us.addArray().add(u.trial()).add(u.taskId()));
            ArrayNode rs = o.putArray("rows");
            rows.forEach(r -> rs.add(ReportJson.row(r)));
            o.set("report", ReportJson.of(info, rows));
            PyJson.writeAtomic(path, o);
        };

        synchronized (lock) {
            save.run();
        }
        ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, ctx.workers()));
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (Unit u : todo) {
                futures.add(pool.submit(() -> {
                    if (ctx.shared().stop.get()) {
                        return null;
                    }
                    Trial.Result r = runner.run(ctx.env(), ctx.tasks().get(u.taskId()),
                            runDir.resolve("tasks").resolve(u.taskId()).resolve("trial-" + u.trial()), u.trial());
                    if (SweRunner.isUsageLimit(r.cli(), r.stderr())) {
                        synchronized (lock) {
                            ctx.shared().usage.add(u.taskId() + "#" + u.trial());
                            ctx.shared().stop.set(true);
                        }
                        return null;
                    }
                    JllmResult measured = measured(r, ctx.env() == null ? Map.of() : ctx.env().setup().pricing());
                    TaskRow row = rowOf(r, u.trial(), measured, ctx.tasks().get(u.taskId()).level());
                    synchronized (lock) {
                        List<String> over = ctx.shared().budget.record(u.taskId(), measured);
                        if (!over.isEmpty()) {
                            row = new TaskRow(row.taskId(), row.passed(), row.outcome(), row.turns(), row.costUsd(), row.durationMs(),
                                    over, row.error(), row.trial(), row.denied(), row.patchBytes(), row.patchFiles(), row.tokensIn(),
                                    row.tokensOut(), row.cacheRead(), row.cacheWrite(), row.thinking(), row.thinkingSource(), row.calls(),
                                    row.callsWithUsage(), row.harness(), row.level());
                        }
                        rows.add(row);
                        save.run();
                        if (ctx.shared().budget.exhausted()) {
                            ctx.shared().stop.set(true);
                        }
                    }
                    log.accept(runId + " " + u.taskId() + "#" + u.trial() + ": "
                            + (Boolean.TRUE.equals(row.passed()) ? "PASS" : Boolean.FALSE.equals(row.passed()) ? "fail" : "ERROR")
                            + " score=" + (r.score() == null ? "None" : PyFmt.floatRepr(r.score())) + " outcome=" + row.outcome()
                            + (row.error() != null && !row.error().isEmpty() ? " (" + row.error() + ")" : ""));
                    return null;
                }));
            }
            for (Future<?> f : futures) {
                try {
                    f.get();
                } catch (ExecutionException e) {
                    if (e.getCause() instanceof IOException io) {
                        throw io;
                    }
                    if (e.getCause() instanceof RuntimeException re) {
                        throw re;
                    }
                    throw new IllegalStateException(e.getCause());
                }
            }
        } catch (InterruptedException e) {
            ctx.shared().stop.set(true);
            pool.shutdownNow();
            throw e;
        } finally {
            pool.shutdown();
        }
        synchronized (lock) {
            save.run();
        }
        Set<Unit> recorded = new HashSet<>();
        rows.forEach(r -> recorded.add(new Unit((int) r.trial(), r.taskId())));
        return new Leaf(rows, (int) units.stream().filter(u -> !recorded.contains(u)).count());
    }
}
