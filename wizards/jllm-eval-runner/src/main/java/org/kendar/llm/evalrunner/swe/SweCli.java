package org.kendar.llm.evalrunner.swe;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.evalrunner.agent.Agents;
import org.kendar.llm.evalrunner.agent.ModelProxy;
import org.kendar.llm.evalrunner.agent.Tuning;
import org.kendar.llm.evalrunner.docker.ContainerError;
import org.kendar.llm.evalrunner.docker.DockerCli;
import org.kendar.llm.evalrunner.docker.Jre;
import org.kendar.llm.evalrunner.job.JobManager;
import org.kendar.llm.evalrunner.report.DatasetIds;
import org.kendar.llm.evalrunner.report.PyFmt;
import org.kendar.llm.evalrunner.run.RunEnv;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * {@code jllm-swe}: one SWE-bench run of the instances given by {@code --id} or the first {@code --limit}: the agent in
 * the instance containers, then the official harness. The batches of a large run and the cost estimate are the
 * driver's. Runs inside the job worker; the docker daemon is the {@code DOCKER_HOST} of the step's environment.
 * <p>Exit codes: 0 ok; 1 failed (also: scoring); 2 bad options; 3 instances left unfinished; 75 provider usage limit or
 * quota (resume with {@code --resume RUN_ID}); 130 interrupted.
 */
public final class SweCli implements JobManager.Step {

    public static final String NAME = "jllm-swe";
    static final int MIN_FREE_RUN_GB = 10; // for the images and containers of a run, not for scoring
    static final int DEFAULT_AGENT_WORKERS = 2;
    static final int DEFAULT_SCORE_WORKERS = 2;
    /** Options that fix the result of a run: a resume may repeat them but not change them. */
    static final List<String> RESUME_FIXED = List.of("dataset", "split", "trials", "provider", "model", "base_url", "thinking",
            "max_turns", "timeout", "max_task_cost", "max_run_cost", "fake", "backend", "source", "net", "network", "memory",
            "cpus", "xmx", "system_prompt_file", "agent", "agent_version", "max_output", "context", "temperature", "max_model_len",
            "model_version", "reasoning_parser", "server_thinking");
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    /** An end of the run with its exit code (the message is logged). */
    static final class Exit extends RuntimeException {
        final int code;

        Exit(int code, String message) {
            super(message);
            this.code = code;
        }
    }

    /** Dataset rows: those of {@code ids}, else the first {@code limit} in dataset order. */
    @FunctionalInterface
    interface Rows {
        List<ObjectNode> select(String dataset, String split, List<String> ids, Integer limit) throws IOException;
    }

    /** Asks the model server for its models; throws when it does not answer. */
    @FunctionalInterface
    interface Probe {
        void ask(String url) throws Exception;
    }

    /** The parsed options ({@code null}: not given). */
    static final class Options {
        String dataset;
        String split;
        String instances;
        List<String> ids = new ArrayList<>();
        Integer limit;
        Integer trials;
        String resume;
        String runId;
        String fake;
        String provider;
        String model;
        String baseUrl;
        List<String> keyEnv = new ArrayList<>();
        String thinking;
        Integer maxTurns;
        Integer timeout;
        Double maxTaskCost;
        Double maxRunCost;
        Integer workers;
        Integer scoreWorkers;
        String net;
        String network;
        boolean pruneImages = true;
        String memory;
        Double cpus;
        String xmx;
        String systemPromptFile;
        String backend;
        String source;
        boolean noScore;
        boolean score;
        String agent;
        String agentVersion;
        Integer context;
        Integer maxOutput;
        Double temperature;
        Integer maxModelLen;
        String modelVersion;
        String reasoningParser;
        String serverThinking;

        /** The value of a {@link #RESUME_FIXED} option, as the spec field. */
        Object fixed(String name) {
            return switch (name) {
                case "dataset" -> dataset;
                case "split" -> split;
                case "trials" -> trials;
                case "provider" -> provider;
                case "model" -> model;
                case "base_url" -> baseUrl;
                case "thinking" -> thinking;
                case "max_turns" -> maxTurns;
                case "timeout" -> timeout;
                case "max_task_cost" -> maxTaskCost;
                case "max_run_cost" -> maxRunCost;
                case "fake" -> fake;
                case "backend" -> backend;
                case "source" -> source;
                case "net" -> net;
                case "network" -> network;
                case "memory" -> memory;
                case "cpus" -> cpus;
                case "xmx" -> xmx;
                case "system_prompt_file" -> systemPromptFile;
                case "agent" -> agent;
                case "agent_version" -> agentVersion;
                case "context" -> context;
                case "max_output" -> maxOutput;
                case "temperature" -> temperature;
                case "max_model_len" -> maxModelLen;
                case "model_version" -> modelVersion;
                case "reasoning_parser" -> reasoningParser;
                case "server_thinking" -> serverThinking;
                default -> throw new IllegalArgumentException(name);
            };
        }
    }

    private final Path repo;
    private final Path results;
    private final Function<Map<String, String>, DockerCli> dockers;
    private final Rows rows;
    private final Probe probe;
    private final SweRunner.InstanceRunner runner;
    private final HarnessFactory harnesses;
    private final long serverWaitMs;
    private final long serverPauseMs;

    /** The harness of a run: the log and the environment of the step. */
    @FunctionalInterface
    interface HarnessFactory {
        SweScorer.Harness of(Map<String, String> env, Consumer<String> log);
    }

    /** {@code repo}: the jllm checkout (results under {@code eval/results}). */
    public SweCli(Path repo) {
        this(repo, repo.resolve("eval").resolve("results"), DockerCli::of, new DatasetIds(repo.resolve("eval").resolve("results"))::select,
                SweCli::ask, SweRunner::runInstance, (env, log) -> SweScorer.process(repo, env, log), 300_000, 10_000);
    }

    /** {@code results}: where the runs ({@code swe/}) and the download cache ({@code _cache/}) are. */
    SweCli(Path repo, Path results, Function<Map<String, String>, DockerCli> dockers, Rows rows, Probe probe, SweRunner.InstanceRunner runner,
           HarnessFactory harnesses, long serverWaitMs, long serverPauseMs) {
        this.repo = repo;
        this.results = results;
        this.dockers = dockers;
        this.rows = rows;
        this.probe = probe;
        this.runner = runner;
        this.harnesses = harnesses;
        this.serverWaitMs = serverWaitMs;
        this.serverPauseMs = serverPauseMs;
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
        } catch (InterruptedException e) {
            job.log("interrupted");
            return 130;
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
            switch (name) {
                case "--fake" -> {
                    if (inline != null) {
                        o.fake = inline;
                    } else if (i + 1 < args.size() && !args.get(i + 1).startsWith("-")) {
                        o.fake = args.get(++i);
                    } else {
                        o.fake = "gold";
                    }
                    if (!Prompts.FAKE_MODES.contains(o.fake)) {
                        throw new Exit(2, "error: argument --fake: invalid choice: '" + o.fake + "' (choose from "
                                + String.join(", ", Prompts.FAKE_MODES) + ")");
                    }
                }
                case "--prune-images" -> o.pruneImages = true;
                case "--no-prune-images" -> o.pruneImages = false;
                case "--no-score" -> o.noScore = true;
                case "--score" -> o.score = true;
                default -> {
                    String v;
                    if (inline != null) {
                        v = inline;
                    } else if (i + 1 < args.size()) {
                        v = args.get(++i);
                    } else {
                        throw new Exit(2, "error: argument " + name + ": expected one argument");
                    }
                    set(o, name, v);
                }
            }
        }
        return o;
    }

    private static void set(Options o, String name, String v) {
        try {
            switch (name) {
                case "--dataset" -> o.dataset = v;
                case "--split" -> o.split = v;
                case "--instances" -> o.instances = v;
                case "--id" -> o.ids.add(v);
                case "--limit" -> o.limit = Integer.valueOf(v);
                case "--trials" -> o.trials = Integer.valueOf(v);
                case "--resume" -> o.resume = v;
                case "--run-id" -> o.runId = v;
                case "--provider" -> o.provider = v;
                case "--model" -> o.model = v;
                case "--base-url" -> o.baseUrl = v;
                case "--key-env" -> o.keyEnv.add(v);
                case "--thinking" -> {
                    if (!Tuning.THINKING_LEVELS.contains(v)) {
                        throw new Exit(2, "error: argument --thinking: invalid choice: '" + v + "'");
                    }
                    o.thinking = v;
                }
                case "--max-turns" -> o.maxTurns = Integer.valueOf(v);
                case "--timeout" -> o.timeout = Integer.valueOf(v);
                case "--max-task-cost" -> o.maxTaskCost = Double.valueOf(v);
                case "--max-run-cost" -> o.maxRunCost = Double.valueOf(v);
                case "--workers" -> o.workers = Integer.valueOf(v);
                case "--score-workers" -> o.scoreWorkers = Integer.valueOf(v);
                case "--net" -> {
                    if (!List.of("closed", "open").contains(v)) {
                        throw new Exit(2, "error: argument --net: invalid choice: '" + v + "'");
                    }
                    o.net = v;
                }
                case "--network" -> o.network = v;
                case "--memory" -> o.memory = v;
                case "--cpus" -> o.cpus = Double.valueOf(v);
                case "--xmx" -> o.xmx = v;
                case "--system-prompt-file" -> o.systemPromptFile = v;
                case "--backend" -> {
                    if (!List.of("container", "host").contains(v)) {
                        throw new Exit(2, "error: argument --backend: invalid choice: '" + v + "'");
                    }
                    o.backend = v;
                }
                case "--source" -> o.source = v;
                case "--agent" -> {
                    if (!RunSpec.AGENTS.contains(v)) {
                        throw new Exit(2, "error: argument --agent: invalid choice: '" + v + "' (choose from "
                                + String.join(", ", RunSpec.AGENTS) + ")");
                    }
                    o.agent = v;
                }
                case "--agent-version" -> o.agentVersion = v;
                case "--context" -> o.context = Integer.valueOf(v);
                case "--max-output" -> o.maxOutput = Integer.valueOf(v);
                case "--temperature" -> o.temperature = Double.valueOf(v);
                case "--max-model-len" -> o.maxModelLen = Integer.valueOf(v);
                case "--model-version" -> o.modelVersion = v;
                case "--reasoning-parser" -> o.reasoningParser = v;
                case "--server-thinking" -> {
                    if (!List.of("on", "off").contains(v)) {
                        throw new Exit(2, "error: argument --server-thinking: invalid choice: '" + v + "'");
                    }
                    o.serverThinking = v;
                }
                default -> throw new Exit(2, "error: unrecognized arguments: " + name);
            }
        } catch (NumberFormatException e) {
            throw new Exit(2, "error: argument " + name + ": invalid value: '" + v + "'");
        }
    }

    static String optionName(String field) {
        return "--" + field.replace('_', '-');
    }

    /** A resume keeps the original parameters: a differing option is refused. */
    static void checkResume(Options a, RunSpec spec) throws IOException {
        List<String> bad = new ArrayList<>();
        Map<String, Object> current = new LinkedHashMap<>();
        current.put("dataset", spec.dataset());
        current.put("split", spec.split());
        current.put("trials", spec.trials());
        current.put("provider", spec.provider());
        current.put("model", spec.model());
        current.put("base_url", spec.baseUrl());
        current.put("thinking", spec.thinking());
        current.put("max_turns", spec.maxTurns());
        current.put("timeout", spec.timeout());
        current.put("max_task_cost", spec.maxTaskCost());
        current.put("max_run_cost", spec.maxRunCost());
        current.put("fake", spec.fake());
        current.put("backend", spec.backend());
        current.put("source", spec.source());
        current.put("net", spec.net());
        current.put("network", spec.network());
        current.put("memory", spec.memory());
        current.put("cpus", spec.cpus());
        current.put("xmx", spec.xmx());
        current.put("system_prompt_file", spec.systemPromptFile());
        current.put("agent", spec.agent());
        current.put("agent_version", spec.agentVersion());
        current.put("max_output", spec.maxOutput());
        current.put("context", spec.context());
        current.put("temperature", spec.temperature());
        current.put("max_model_len", spec.maxModelLen());
        current.put("model_version", spec.modelVersion());
        current.put("reasoning_parser", spec.reasoningParser());
        current.put("server_thinking", spec.serverThinking());
        for (String n : RESUME_FIXED) {
            Object given = a.fixed(n);
            if (given != null && !given.equals(current.get(n))) {
                bad.add(optionName(n));
            }
        }
        if (spec.systemPromptFile() != null) {
            Path p = Path.of(spec.systemPromptFile());
            if (!Files.isRegularFile(p) || !Profile.sha256(p).equals(spec.systemPromptSha256())) {
                bad.add("the system prompt file " + p + " changed or is missing since the run started");
            }
        }
        if (!a.ids.isEmpty() && !a.ids.equals(spec.instanceIds())) {
            bad.add("--id");
        }
        if (a.limit != null && a.limit != spec.instanceIds().size()) {
            bad.add("--limit");
        }
        if (!bad.isEmpty()) {
            throw new Exit(1, "ERROR: a resume keeps the original parameters; differing: " + String.join("; ", bad));
        }
    }

    /** Values of the key variables to hand to the CLI; an error when the provider's one is missing. */
    static Map<String, String> checkKeys(RunSpec spec, Map<String, String> env) {
        List<String> names = SweRunner.keyEnvNames(spec.provider(), spec.keyEnv());
        List<String> missing = names.stream().filter(n -> env.get(n) == null || env.get(n).isEmpty()).toList();
        if (!missing.isEmpty()) {
            throw new Exit(1, "ERROR: no API key in the environment: set " + String.join(", ", missing)
                    + " (or use --fake for a run without a model)");
        }
        Map<String, String> out = new LinkedHashMap<>();
        names.forEach(n -> out.put(n, env.get(n)));
        return out;
    }

    /**
     * Any answer below 500 means the server is up: a hosted API answers 401 or 404 to an unauthenticated {@code /models}
     * (Anthropic's is {@code /v1/models}, behind the key). A 5xx (llama.cpp loading a model: 503) or no answer is waited for.
     */
    static void ask(String url) throws Exception {
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).followRedirects(HttpClient.Redirect.NORMAL).build();
        HttpResponse<Void> r = http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30)).build(),
                HttpResponse.BodyHandlers.discarding());
        if (r.statusCode() >= 500) {
            throw new IOException("HTTP Error " + r.statusCode());
        }
    }

    /**
     * A run on a server of ours ({@code --base-url}) starts only when the server answers: it is asked for its models for
     * up to 5 minutes (a busy or reloading server may need minutes). No server, no run.
     */
    void checkModelServer(RunSpec spec, Consumer<String> log) throws InterruptedException {
        if (spec.fake() != null || spec.baseUrl() == null || spec.baseUrl().isEmpty()) {
            return;
        }
        String url = spec.baseUrl().replaceAll("/+$", "") + "/models";
        long deadline = System.currentTimeMillis() + serverWaitMs;
        while (true) {
            try {
                probe.ask(url);
                return;
            } catch (InterruptedException e) {
                throw e;
            } catch (Exception e) { // any failure to answer
                if (System.currentTimeMillis() >= deadline) {
                    throw new Exit(1, "ERROR: the model server does not answer at " + url + " (" + e + "); start it, then run again");
                }
                log.accept("waiting for the model server at " + url + " (" + e + ")");
                Thread.sleep(serverPauseMs);
            }
        }
    }

    RunSpec specOf(Options a, List<String> ids, int trials) throws IOException {
        if (a.fake == null && (a.provider == null || a.provider.isEmpty() || a.model == null || a.model.isEmpty())) {
            throw new Exit(1, "ERROR: --provider and --model are required (there is no default model), or --fake for a run without a model");
        }
        String agent = or(a.agent, "jllm");
        if (a.fake == null) {
            try {
                ModelProxy.upstream(a.provider, a.baseUrl);
            } catch (IllegalArgumentException e) {
                throw new Exit(1, "ERROR: " + e.getMessage());
            }
        }
        int context = a.context == null || a.context == 0 ? Tuning.DEFAULT_CONTEXT : a.context;
        try {
            return new RunSpec(ids, or(a.dataset, RunSpec.DEFAULT_DATASET), or(a.split, RunSpec.DEFAULT_SPLIT), trials, a.provider,
                    a.model, a.baseUrl, or(a.thinking, Tuning.DEFAULT_THINKING),
                    a.maxTurns == null || a.maxTurns == 0 ? RunSpec.DEFAULT_MAX_TURNS : a.maxTurns,
                    a.timeout == null || a.timeout == 0 ? RunSpec.DEFAULT_TIMEOUT : a.timeout, a.maxTaskCost, a.maxRunCost, a.fake,
                    a.backend != null ? a.backend : "edits".equals(a.fake) ? "host" : "container", or(a.source, RunSpec.DEFAULT_SOURCE),
                    a.network, or(a.net, "closed"), or(a.memory, "4g"), a.cpus == null || a.cpus == 0 ? 2.0 : a.cpus, or(a.xmx, "1g"),
                    a.systemPromptFile == null ? null : Path.of(a.systemPromptFile).toAbsolutePath().normalize().toString(),
                    a.systemPromptFile == null ? null : Profile.sha256(Path.of(a.systemPromptFile)), a.keyEnv, agent,
                    "jllm".equals(agent) ? null : or(a.agentVersion, "opencode".equals(agent) ? Agents.DEFAULT_OPENCODE_VERSION
                            : Agents.DEFAULT_MINI_VERSION),
                    a.maxOutput == null || a.maxOutput == 0 ? Tuning.DEFAULT_MAX_OUTPUT : a.maxOutput, context,
                    a.temperature == null ? Tuning.DEFAULT_TEMPERATURE : a.temperature,
                    a.maxModelLen == null || a.maxModelLen == 0 ? context : a.maxModelLen, or(a.modelVersion, "unknown"),
                    or(a.reasoningParser, "unknown"), or(a.serverThinking, "unknown"));
        } catch (IllegalArgumentException e) {
            throw new Exit(1, "ERROR: " + e.getMessage());
        }
    }

    private static String or(String v, String otherwise) {
        return v == null || v.isEmpty() ? otherwise : v;
    }

    /** (limit, trials) of a new run: {@code --limit} or {@code --id} is required; fake runs have one trial. */
    static int[] sizeOf(Options a, boolean fake) {
        if (!a.ids.isEmpty() && a.limit != null) {
            throw new Exit(1, "ERROR: --id and --limit exclude each other");
        }
        if (a.ids.isEmpty() && a.limit == null) {
            throw new Exit(1, "ERROR: give --limit or --id (the eval runner lists and batches larger selections)");
        }
        if (a.limit != null && a.limit < 1) {
            throw new Exit(1, "ERROR: --limit must be at least 1");
        }
        int limit = a.limit == null ? -1 : a.limit;
        if (fake) {
            if (a.trials != null && a.trials != 1) {
                throw new Exit(1, "ERROR: fake runs have one trial: the fake provider is deterministic");
            }
            return new int[]{limit, 1};
        }
        if (a.trials != null && a.trials < 1) {
            throw new Exit(1, "ERROR: --trials must be at least 1");
        }
        return new int[]{limit, a.trials == null ? 1 : a.trials};
    }

    /** (agent workers, score workers): the options, else the defaults within what the daemon fits. */
    static int[] workersOf(DockerCli.DaemonInfo info, Options a, Consumer<String> log) {
        Integer workers = a.workers == null || a.workers == 0 ? null : a.workers;
        Integer score = a.scoreWorkers == null || a.scoreWorkers == 0 ? null : a.scoreWorkers;
        if (info == null) {
            return new int[]{workers == null ? 1 : workers, score == null ? 1 : score};
        }
        int proposal = DockerCli.proposeWorkers(info.ncpu(), info.memTotal());
        int w = workers == null ? Math.min(DEFAULT_AGENT_WORKERS, proposal) : workers;
        int s = score == null ? Math.min(DEFAULT_SCORE_WORKERS, proposal) : score;
        if (w > proposal) {
            log.accept("WARNING: " + w + " workers is above the " + proposal + " this daemon fits (CPU and memory).");
        }
        return new int[]{w, s};
    }

    int main(Options a, Map<String, String> env, Consumer<String> log) throws Exception {
        Map<String, Double> pricing = RunEnv.pricing(env);
        RunState state = null;
        RunSpec spec;
        List<Instance> instances;
        String runId;
        Path runDir;
        if (a.resume != null) {
            runDir = results.resolve("swe").resolve(a.resume);
            if (!Files.isRegularFile(runDir.resolve("run.json"))) {
                throw new Exit(1, "ERROR: no run to resume: " + runDir);
            }
            state = RunState.load(runDir);
            spec = state.spec();
            checkResume(a, spec);
            instances = Instance.load(runDir.resolve("instances.jsonl"), null, null);
            runId = a.resume;
        } else {
            boolean fake = a.fake != null;
            int[] size = sizeOf(a, fake);
            Integer limit = size[0] < 0 ? null : size[0];
            if (a.instances != null) {
                instances = Instance.load(Path.of(a.instances), a.ids, limit);
                if (!a.ids.isEmpty() && instances.size() != new HashSet<>(a.ids).size()) {
                    throw new Exit(1, "ERROR: not all --id are in " + a.instances);
                }
            } else {
                instances = new ArrayList<>();
                try {
                    for (ObjectNode r : rows.select(or(a.dataset, RunSpec.DEFAULT_DATASET), or(a.split, RunSpec.DEFAULT_SPLIT),
                            a.ids, limit)) {
                        instances.add(Instance.of(r));
                    }
                } catch (IllegalArgumentException e) {
                    throw new Exit(1, e.getMessage());
                }
            }
            if (instances.isEmpty()) {
                throw new Exit(1, "ERROR: no instances selected");
            }
            spec = specOf(a, instances.stream().map(Instance::instanceId).toList(), size[1]);
            runId = a.runId != null ? a.runId : STAMP.format(LocalDateTime.now());
            runDir = results.resolve("swe").resolve(runId);
            if (Files.exists(runDir)) {
                throw new Exit(1, "ERROR: run folder exists (use --resume): " + runDir);
            }
        }

        Map<String, String> keys = spec.fake() != null ? Map.of() : checkKeys(spec, env);
        checkModelServer(spec, log);
        boolean willScore = !a.noScore && (a.score || a.instances == null);
        DockerCli docker = null;
        DockerCli.DaemonInfo info = null;
        if ("container".equals(spec.backend())) {
            docker = dockers.apply(env);
            try {
                info = docker.connect();
                Double free = docker.freeDiskGb(info.root());
                if (free != null && free < MIN_FREE_RUN_GB) {
                    throw new Exit(1, "ERROR: the Docker root has " + PyFmt.fixed(free, 1) + " GB free (need " + MIN_FREE_RUN_GB
                            + " GB at least): free space first (docker image prune, docker builder prune)");
                }
                if (spec.fake() == null && "closed".equals(spec.net())) {
                    docker.checkInternalNetwork(spec.network());
                } else if ("open".equals(spec.net()) && spec.network() != null && !spec.network().isEmpty()) {
                    docker.checkNetworkExists(spec.network());
                }
                if (willScore) {
                    if (free == null) {
                        log.accept("WARNING: cannot read the free disk of the Docker root; scoring with --cache_level env needs about "
                                + SweScorer.MIN_FREE_GB + " GB.");
                    } else if (free < SweScorer.MIN_FREE_GB) {
                        log.accept("WARNING: the Docker root has " + PyFmt.fixed(free, 0) + " GB free; scoring with --cache_level env "
                                + "needs about " + SweScorer.MIN_FREE_GB + " GB.");
                    }
                }
            } catch (ContainerError e) {
                throw new Exit(1, "ERROR: " + e.getMessage());
            }
        }
        int[] workers = workersOf(info, a, log);

        Integer remaining = null;
        if (state != null) {
            remaining = state.unfinished();
            if (remaining == 0 && state.scored()) {
                log.accept("nothing to do: the run is finished and scored");
                return 0;
            }
        }
        log.accept("run " + runId + (remaining != null ? " (resume: " + remaining + " to run)" : "") + ": " + spec.instanceIds().size()
                + " instance(s) x " + spec.trials() + " trial(s), agent " + spec.agent() + ", model " + SweRunner.modelName(spec) + ", network " + spec.networkMode()
                + ", " + workers[0] + " worker(s)" + (spec.capped() ? ", capped: not a benchmark result" : ""));

        Path jar;
        Jre jre;
        Path opencode = null;
        Path miniBundle = null;
        try {
            Path cache = results.resolve("_cache");
            boolean jllm = "jllm".equals(spec.agent());
            jar = jllm ? RunEnv.findJar(repo, env) : null;
            jre = jllm && "container".equals(spec.backend()) ? Jre.ensure(cache) : null;
            if ("opencode".equals(spec.agent())) {
                opencode = Agents.ensureOpencode(cache, spec.agentVersion());
            }
            // the instance images have no Python of their own for the proxy (theirs is the code under test): the bundle's
            if ("container".equals(spec.backend()) && (spec.fake() == null || "mini".equals(spec.agent()))) {
                miniBundle = Agents.ensureMiniBundle(cache, "mini".equals(spec.agent()) ? spec.agentVersion() : Agents.DEFAULT_MINI_VERSION,
                        docker, SweRunner.ensureImage(docker, spec.instanceIds().get(0)), log);
            }
        } catch (IOException | ContainerError e) {
            throw new Exit(1, "ERROR: " + e.getMessage());
        }
        SweRunner.Env runEnv = new SweRunner.Env(jar, Profile.settingsFile(repo), docker, jre, keys, env, a.pruneImages && !willScore,
                opencode, miniBundle);
        if (state == null) {
            state = SweRunner.startState(runDir, spec, runEnv, workers[0], RunEnv.gitCommit(repo, env));
            Instance.write(instances, runDir.resolve("instances.jsonl"));
        }
        int code;
        try {
            code = SweRunner.execute(state, instances, runDir, runEnv, workers[0], pricing, runner, log);
        } catch (InterruptedException e) {
            log.accept("interrupted. Resume with: jllm-swe --resume " + runId);
            return 130;
        }
        if (code == SweRunner.EXIT_USAGE_LIMIT || code == SweRunner.EXIT_INCOMPLETE) {
            log.accept("run is incomplete (" + state.unfinished() + " unfinished). Resume with: jllm-swe --resume " + runId);
            return code;
        }
        if (willScore) {
            log.accept("scoring (official harness)");
            boolean scored = SweScorer.score(state, runDir, workers[1], harnesses.of(env, log), log);
            if (a.pruneImages && docker != null) {
                for (String id : spec.instanceIds()) {
                    docker.removeImage(SweRunner.imageKey(id));
                }
            }
            if (!scored) {
                return 1;
            }
        }
        log.accept("run folder: " + runDir);
        return 0;
    }
}
