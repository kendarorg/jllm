package org.kendar.llm.evalrunner.swe;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.JsonNode;
import org.kendar.llm.evalrunner.agent.AgentRun;
import org.kendar.llm.evalrunner.agent.Agents;
import org.kendar.llm.evalrunner.docker.Container;
import org.kendar.llm.evalrunner.docker.ContainerError;
import org.kendar.llm.evalrunner.docker.DockerCli;
import org.kendar.llm.evalrunner.docker.Downloads;
import org.kendar.llm.evalrunner.docker.Exec;
import org.kendar.llm.evalrunner.docker.Jre;
import org.kendar.llm.evalrunner.docker.Processes;
import org.kendar.llm.evalrunner.docker.Tar;
import org.kendar.llm.evalrunner.job.Cleanups;
import org.kendar.llm.evalrunner.report.PyFmt;
import org.kendar.llm.evalrunner.report.PyJson;
import org.kendar.llm.evalrunner.run.JllmParams;
import org.kendar.llm.evalrunner.run.JllmResult;
import org.kendar.llm.evalrunner.run.RunBudget;
import org.kendar.llm.evalrunner.run.RunEnv;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * One jllm-cli run per instance and trial, in the instance container; {@code predictions.jsonl} per trial. Run folder:
 * <pre>
 *     run.json                       spec, run info, one row per finished (trial, instance), "report"
 *     instances.jsonl                the dataset rows of the run
 *     trial-N/predictions.jsonl      official SWE-bench format, one line per finished instance
 *     trial-N/instances/&lt;id&gt;/        jllm-result.json, cli-output.txt, patch.diff
 * </pre>
 * A run is resumable: an instance counts as finished once its final row is in {@code run.json}.
 */
public final class SweRunner {

    public static final int EXIT_OK = 0;
    /** Instances left unfinished (run cost cap, setup failures). */
    public static final int EXIT_INCOMPLETE = 3;
    /** The provider refused: usage limit or quota; resume later. */
    public static final int EXIT_USAGE_LIMIT = 75;
    public static final String API_FAILURE = "API call failed";
    static final int API_DOWN_STREAK = 3;
    static final List<String> SETUP_OUTCOMES = List.of("setup_failed", "setup_error");
    static final Pattern USAGE_LIMIT = Pattern.compile("usage limit|limit reached|insufficient[_ ]quota|exceeded your .{0,40}(quota|limit)|"
            + "credit balance|quota (exceeded|exhausted|reached)|billing", Pattern.CASE_INSENSITIVE);
    /** A 429 counts as a quota stop only with these words: a plain per-minute rate limit is not one. */
    static final Pattern QUOTA_WORDS = Pattern.compile("quota|credit|billing|usage limit|spend|budget|exhausted", Pattern.CASE_INSENSITIVE);

    public static final String NAMESPACE = "swebench";
    public static final String REPO_DIR = "/testbed";
    public static final String JLLM_DIR = Container.JLLM_DIR;
    public static final String OUT_DIR = Container.OUT_DIR;
    /** The environment the image activates through ~/.bashrc, which a non-interactive shell does not read. */
    public static final String CONDA_PATH = "/opt/miniconda3/envs/testbed/bin:/opt/miniconda3/bin";
    public static final String BASE_PATH = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin";
    public static final Map<String, String> PROVIDER_KEYS = Map.of(
            "anthropic", "ANTHROPIC_API_KEY",
            "openai", "OPENAI_API_KEY",
            "openaiGpt62", "OPENAI_API_KEY",
            "gemini", "GEMINI_API_KEY",
            "grok", "GROK_API_KEY",
            "qwen", "QWEN_API_KEY");
    private static final DateTimeFormatter ISO_SECONDS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

    /** The prediction of one instance, official format. */
    public record Prediction(String instanceId, String model, String patch) {
        public String toJson() {
            ObjectNode o = JsonNodeFactory.instance.objectNode();
            o.put("instance_id", instanceId);
            o.put("model_name_or_path", model);
            o.put("model_patch", patch);
            return PyJson.dumps(o);
        }
    }

    /**
     * @param result measured: the runner's time and, with the model proxy, its turns, tokens and cost
     *               ({@link AgentRun#measured})
     * @param own    the agent's own result (its usage figures kept beside the proxy's)
     * @param proxy  the proxy's summary; null without one (fake, setup failure)
     */
    public record Attempt(Prediction prediction, JllmResult result, JllmResult own, JsonNode proxy, String stderr, long patchBytes,
                          long patchFiles) {
        static Attempt failed(Instance inst, RunSpec spec, String outcome, String error) {
            JllmResult r = JllmResult.of(outcome, error);
            return new Attempt(new Prediction(inst.instanceId(), modelName(spec), ""), r, r, null, "", 0, 0);
        }
    }

    /** The PATH of the agent's commands in an instance container: the testbed's conda first. */
    static final String AGENT_PATH = "/opt/miniconda3/envs/testbed/bin:/opt/miniconda3/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin";

    /**
     * What is shared by every instance of a session.
     *
     * @param docker           the daemon (container backend), else null
     * @param keys             name -> value, from the environment of the runner; never written anywhere
     * @param hostEnv          environment of host processes (git, java: host backend)
     * @param pruneAfterAgent  remove the instance image once its agent run ended (not when scoring follows)
     * @param opencode         the opencode release archive ({@code --agent opencode}), else null
     * @param miniBundle       the mini-SWE-agent bundle: mini, and the Python of the model proxy; null for a fake run
     */
    public record Env(Path jar, Path settings, DockerCli docker, Jre jre, Map<String, String> keys, Map<String, String> hostEnv,
                      boolean pruneAfterAgent, Path opencode, Path miniBundle) {
    }

    /** Runs one instance: never throws for a failing agent run (the failure is in the result). */
    @FunctionalInterface
    public interface InstanceRunner {
        Attempt run(Instance inst, int trial, RunSpec spec, Env env, Path trialDir, Map<String, Double> pricing) throws Exception;
    }

    /** The containers running now, removed when the run is stopped. */
    static final Set<Container> ACTIVE = ConcurrentHashMap.newKeySet();

    private SweRunner() {
    }

    public static String modelName(RunSpec spec) {
        if (spec.fake() != null) {
            return "fake/" + spec.fake();
        }
        return ((spec.provider() == null ? "default" : spec.provider()) + "/" + (spec.model() == null ? "" : spec.model()))
                .replaceAll("/+$", "");
    }

    /** Name of the prebuilt instance image, as swebench makes it ({@code TestSpec.instance_image_key}). */
    public static String imageKey(String instanceId) {
        return (NAMESPACE + "/sweb.eval.x86_64." + instanceId.toLowerCase(java.util.Locale.ROOT) + ":latest").replace("__", "_1776_");
    }

    /** Names of the environment variables that carry the provider key into the container (values are never recorded). */
    public static List<String> keyEnvNames(String provider, List<String> extra) {
        LinkedHashSet<String> names = new LinkedHashSet<>();
        if (provider != null && PROVIDER_KEYS.containsKey(provider)) {
            names.add(PROVIDER_KEYS.get(provider));
        }
        names.addAll(extra);
        return new ArrayList<>(names);
    }

    /** The prebuilt instance image, pulled when missing. */
    public static String ensureImage(DockerCli docker, String instanceId) {
        String key = imageKey(instanceId);
        if (docker.imageExists(key)) {
            return key;
        }
        try {
            docker.pull(key);
        } catch (ContainerError e) {
            throw new ContainerError(e.getMessage() + "; build it with python -m swebench.harness.prepare_images --namespace none");
        }
        return key;
    }

    public static JllmParams params(RunSpec spec, String settingsFile, Map<String, Double> pricing, String promptFile) {
        return new JllmParams(spec.limits(), spec.fake() != null ? "fake" : spec.provider(), spec.fake() != null ? null : spec.model(),
                spec.baseUrl(), null, null, false, spec.thinking(), promptFile, settingsFile, pricing, List.of());
    }

    /** The provider refused for quota or usage reasons (not a plain per-minute rate limit): stop and resume later. */
    public static boolean isUsageLimit(JllmResult result, String stderr) {
        if (result.completed()) {
            return false;
        }
        String tail = stderr.length() > 4000 ? stderr.substring(stderr.length() - 4000) : stderr;
        String text = (result.error() == null ? "" : result.error()) + "\n" + tail;
        return USAGE_LIMIT.matcher(text).find() || (text.contains("429") && QUOTA_WORDS.matcher(text).find());
    }

    /**
     * The CLI has no price option, so a cost of 0 with tokens used is computed here from {@code PRICE_*} (USD per
     * million tokens).
     */
    public static JllmResult priced(JllmResult r, Map<String, Double> pricing) {
        JllmResult.Usage u = r.usage();
        if (pricing.isEmpty() || r.costUsd() != 0 || (u.input() == 0 && u.output() == 0 && u.cacheRead() == 0 && u.cacheCreation() == 0)) {
            return r;
        }
        double usd = (u.input() * pricing.getOrDefault("input", 0.0) + u.output() * pricing.getOrDefault("output", 0.0)
                + u.cacheRead() * pricing.getOrDefault("cache-read", 0.0) + u.cacheCreation() * pricing.getOrDefault("cache-write", 0.0)) / 1e6;
        return r.withCost(usd);
    }

    static JllmResult finish(JllmResult result, Integer rc, Map<String, Double> pricing) {
        result = priced(result, pricing);
        if (rc == null) {
            return JllmResult.MISSING.equals(result.outcome()) ? result.withOutcome("timeout", "hard timeout") : result;
        }
        if (!result.completed() && result.error() == null) {
            result = result.withOutcome(result.outcome(), JllmResult.exitCodeMeaning(rc));
        }
        // denied calls keep the outcome (the patch is still scored); the count is recorded in the Denied column
        return result;
    }

    private static void writeOutputs(Path instDir, byte[] resultJson, String stdout, String stderr, String patch) throws IOException {
        Files.createDirectories(instDir);
        if (resultJson != null) {
            Files.write(instDir.resolve("jllm-result.json"), resultJson);
        }
        Files.writeString(instDir.resolve("cli-output.txt"), stdout + "\n--- stderr ---\n" + stderr, StandardCharsets.UTF_8);
        Files.writeString(instDir.resolve("patch.diff"), patch, StandardCharsets.UTF_8);
    }

    /** The agent runs of a run ({@link AgentRun}), the same as harness-bench's. */
    static AgentRun.Setup setup(RunSpec spec, Env env, Map<String, Double> pricing) {
        return new AgentRun.Setup(spec.agent(), env.jar(), env.settings(), env.jre(), env.opencode(), env.keys(), spec.provider(),
                spec.model(), spec.baseUrl(), spec.tuning(), spec.xmx(), spec.fake() != null, pricing,
                spec.systemPromptFile() == null ? null : Path.of(spec.systemPromptFile()));
    }

    /**
     * The agent in the instance container, as in harness-bench ({@link AgentRun}): the history stripped (as root), then
     * {@code /testbed} and the testbed environment given to user 1000, the agent behind the model proxy; the patch is
     * taken also after a crash or a timeout.
     */
    static Attempt runInContainer(Instance inst, RunSpec spec, Env env, Path instDir, int trial, String prompt,
                                  Map<String, Double> pricing) throws IOException {
        String image = ensureImage(env.docker(), inst.instanceId());
        Container c = new Container(env.docker(), new DockerCli.ContainerSpec(image,
                Container.safeName("jllm-swe", instDir.getParent().getParent().getParent().getFileName().toString(), "t" + trial,
                        inst.instanceId()), spec.memory(), spec.cpus(), 4096, spec.containerNetwork(), Map.of("jllm-swe", "1")));
        ACTIVE.add(c);
        AgentRun.Outcome o;
        String patch;
        try {
            c.start();
            History.Git git = History.containerGit(c, REPO_DIR);
            String anchor = History.strip(git);
            History.check(git, inst.baseCommit());
            o = AgentRun.run(setup(spec, env, pricing), new AgentRun.Place(REPO_DIR, List.of(REPO_DIR, "/opt/miniconda3/envs/testbed"),
                    Agents.BUNDLE_PYTHON, env.miniBundle(), AGENT_PATH), c, prompt, spec.timeout(), instDir);
            patch = History.diff(git, anchor);
        } finally {
            ACTIVE.remove(c);
            c.remove();
            if (env.pruneAfterAgent()) {
                env.docker().removeImage(imageKey(inst.instanceId()));
            }
        }
        Files.writeString(instDir.resolve("patch.diff"), patch, StandardCharsets.UTF_8);
        if (o.error() != null) {
            return new Attempt(new Prediction(inst.instanceId(), modelName(spec), ""), JllmResult.of("setup_error", o.error()), o.cli(),
                    o.proxy(), o.stderr(), 0, 0);
        }
        long[] stats = History.patchStats(patch);
        return new Attempt(new Prediction(inst.instanceId(), modelName(spec), patch), AgentRun.measured(o.cli(), o.agentMs(), o.proxy(),
                pricing), o.cli(), o.proxy(), o.stderr(), stats[0], stats[1]);
    }

    /** Fake smoke runs on a local fixture only: the real-model path never gets here (see {@link RunSpec}). */
    static Attempt runOnHost(Instance inst, RunSpec spec, JllmParams params, Env env, Path instDir, String prompt)
            throws IOException, InterruptedException {
        Path repo = instDir.resolve("repo");
        History.Git git = History.hostGit(repo, env.hostEnv());
        String anchor = History.prepare(git, spec.source().replace("{repo}", inst.repo()), inst.baseCommit(), repo);
        Path home = Files.createDirectories(instDir.resolve("home"));
        List<String> cmd = new ArrayList<>(List.of(RunEnv.javaExe(env.hostEnv()), "-Djllm.home=" + home, "-Duser.home=" + home,
                "-jar", env.jar().toString(), "--trust-project"));
        cmd.addAll(params.cliArgs(repo.toString(), instDir.resolve("jllm-result.json").toString()));
        cmd.addAll(List.of("--prompt", prompt));
        Processes.Result p = Processes.run(cmd, env.hostEnv(), null, null, Duration.ofSeconds(spec.timeout() + 60L));
        String out = p.outText();
        String err = p.exit() == null ? "" : p.errText();
        String patch = History.diff(git, anchor);
        writeOutputs(instDir, null, out, err, patch);
        JllmResult result = finish(JllmResult.read(instDir.resolve("jllm-result.json")), p.exit(), params.pricing());
        long[] stats = History.patchStats(patch);
        return new Attempt(new Prediction(inst.instanceId(), modelName(spec), patch), result, result, null, err, stats[0], stats[1]);
    }

    /** Never throws for a failing agent run: failure is in the result. Setup problems come back as {@code setup_failed}. */
    public static Attempt runInstance(Instance inst, int trial, RunSpec spec, Env env, Path trialDir, Map<String, Double> pricing)
            throws InterruptedException {
        Path instDir = trialDir.resolve("instances").resolve(inst.instanceId());
        try {
            if (Files.exists(instDir)) {
                deleteTree(instDir); // a previous, interrupted attempt: discarded
            }
            Files.createDirectories(instDir);
            String prompt = spec.fake() != null ? Prompts.fake(inst, spec.fake()) : Prompts.issue(inst);
            if ("host".equals(spec.backend())) {
                return runOnHost(inst, spec, params(spec, env.settings().toString(), pricing, spec.systemPromptFile()), env, instDir, prompt);
            }
            return runInContainer(inst, spec, env, instDir, trial, prompt, pricing);
        } catch (RuntimeException | IOException e) { // ContainerError is a RuntimeException
            String msg = e.getMessage() == null ? e.toString() : e.getMessage();
            try {
                Files.createDirectories(instDir);
                Files.writeString(instDir.resolve("setup-error.txt"), msg, StandardCharsets.UTF_8);
            } catch (IOException ignored) {
                // the row carries the error
            }
            return Attempt.failed(inst, spec, "setup_failed", msg);
        }
    }

    static void deleteTree(Path dir) {
        try (Stream<Path> s = Files.walk(dir)) {
            s.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    p.toFile().setWritable(true);
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // ignore_errors
                }
            });
        } catch (IOException ignored) {
            // ignore_errors
        }
    }

    // ---- rows and predictions

    public static ObjectNode row(Instance inst, int trial, Attempt a, List<String> over) {
        JllmResult res = a.result();
        ObjectNode o = JsonNodeFactory.instance.objectNode();
        o.put("task_id", inst.instanceId());
        o.put("trial", trial);
        o.put("outcome", res.outcome());
        o.put("turns", res.turns());
        o.put("cost_usd", res.costUsd());
        o.put("duration_ms", res.durationMs());
        ArrayNode overCap = o.putArray("over_cap");
        over.forEach(overCap::add);
        o.put("error", res.error());
        o.put("denied", res.deniedCount());
        // a non-empty patch is not a pass: this is the pre-scoring column
        if (SETUP_OUTCOMES.contains(res.outcome())) {
            o.putNull("passed");
        } else {
            o.put("passed", !a.prediction().patch().isBlank());
        }
        o.put("patch_bytes", a.patchBytes());
        o.put("patch_files", a.patchFiles());
        o.put("tokens_in", res.usage().input());
        o.put("tokens_out", res.usage().output());
        o.put("cache_read", res.usage().cacheRead());
        o.put("cache_write", res.usage().cacheCreation());
        JsonNode p = a.proxy();
        o.put("thinking", p == null ? 0 : p.path("thinking").asLong(0));
        o.put("thinking_source", AgentRun.tokenSource(p));
        o.put("calls", p == null ? 0 : p.path("calls").asLong(0));
        o.put("calls_with_usage", p == null ? 0 : p.path("calls_with_usage").asLong(0));
        JllmResult.Usage own = a.own().usage();
        o.putObject("harness_usage").put("input", own.input()).put("output", own.output()).put("thinking", own.thinking())
                .put("cache_read", own.cacheRead()).put("cache_write", own.cacheCreation());
        o.putNull("resolution");
        return o;
    }

    public static Path trialDir(Path runDir, int trial) {
        return runDir.resolve("trial-" + trial);
    }

    /** Each {@code predictions.jsonl} deduplicated by instance_id (the last line wins), in instance order. */
    static void rewritePredictions(Path runDir, int trials, List<String> order) throws IOException {
        for (int t = 1; t <= trials; t++) {
            Path f = trialDir(runDir, t).resolve("predictions.jsonl");
            if (!Files.isRegularFile(f)) {
                continue;
            }
            Map<String, String> byId = new HashMap<>();
            for (String line : PyFmt.splitLines(Files.readString(f, StandardCharsets.UTF_8))) {
                if (!line.isBlank()) {
                    byId.put(PyJson.MAPPER.readTree(line).path("instance_id").asText(), line);
                }
            }
            StringBuilder b = new StringBuilder();
            for (String id : order) {
                if (byId.containsKey(id)) {
                    b.append(byId.get(id)).append('\n');
                }
            }
            Files.writeString(f, b.toString(), StandardCharsets.UTF_8);
        }
    }

    static ObjectNode infoParams(RunSpec spec, Env env, int workers) throws IOException {
        ObjectNode d = JsonNodeFactory.instance.objectNode();
        d.put("dataset", spec.dataset());
        d.put("split", spec.split());
        ArrayNode ids = d.putArray("instances");
        spec.instanceIds().forEach(ids::add);
        d.put("trials", spec.trials());
        d.set("limits", spec.limits().toJson());
        d.put("provider", spec.fake() != null ? "fake" : spec.provider());
        d.put("model", spec.fake() != null ? null : spec.model());
        d.put("fake", spec.fake() == null || spec.fake().isEmpty() ? "no" : spec.fake());
        d.put("backend", spec.backend());
        d.put("network", spec.networkMode());
        d.put("isolated", spec.fake() != null || "closed".equals(spec.net()));
        d.put("workers", workers);
        if ("container".equals(spec.backend())) {
            d.putObject("container").put("memory", spec.memory()).put("cpus", spec.cpus()).put("xmx", spec.xmx());
        } else {
            d.put("container", "host");
        }
        d.put("agent", spec.agent());
        d.put("subagents", "denied (task tool)");
        ObjectNode sha = d.putObject("sha256");
        ObjectNode tuning = d.putObject("tuning");
        tuning.put("thinking", spec.thinking());
        tuning.put("max_output", spec.maxOutput());
        tuning.put("context", spec.context());
        tuning.put("temperature", spec.temperature());
        ObjectNode server = d.putObject("server");
        server.put("model_version", spec.modelVersion());
        server.put("reasoning_parser", spec.reasoningParser());
        server.put("thinking_default", spec.serverThinking());
        server.put("max_model_len", spec.maxModelLen());
        if (env.miniBundle() != null) {
            sha.put("mini_bundle", Downloads.sha256(env.miniBundle()));
        }
        if (!"jllm".equals(spec.agent())) {
            d.put("agent_version", spec.agentVersion());
            if (env.opencode() != null) {
                sha.put("opencode", Downloads.sha256(env.opencode()));
            }
            return d;
        }
        sha.put("settings", Profile.sha256(env.settings()));
        sha.put("jar", Profile.sha256(env.jar()));
        sha.put("system_prompt", Profile.systemPromptSha256(env.jar(), spec.systemPromptFile() == null ? null : Path.of(spec.systemPromptFile())));
        if (env.jre() != null) {
            sha.put("jre", env.jre().sha256());
            sha.put("jre_version", env.jre().version());
        }
        return d;
    }

    public static RunState startState(Path runDir, RunSpec spec, Env env, int workers, String commit) throws IOException {
        Files.createDirectories(runDir);
        ObjectNode info = JsonNodeFactory.instance.objectNode();
        info.put("date", ISO_SECONDS.format(LocalDateTime.now()));
        info.put("commit", commit);
        info.put("harness", spec.agent());
        info.set("params", infoParams(spec, env, workers));
        RunState state = new RunState(runDir.resolve("run.json"), spec, info, List.of(), false);
        state.save();
        return state;
    }

    /** Removes the containers of the running instances (a stopped run). */
    static void removeActive() {
        for (Container c : List.copyOf(ACTIVE)) {
            try {
                c.remove();
            } catch (RuntimeException ignored) {
                // best effort
            }
        }
    }

    /**
     * Runs the instances (and trials) that have no final row yet. Returns {@link #EXIT_OK}, {@link #EXIT_INCOMPLETE} or
     * {@link #EXIT_USAGE_LIMIT} (the interrupted and the remaining instances stay unfinished; resume with --resume).
     */
    public static int execute(RunState state, List<Instance> instances, Path runDir, Env env, int workers,
                              Map<String, Double> pricing, InstanceRunner runner, Consumer<String> log)
            throws IOException, InterruptedException {
        RunSpec spec = state.spec();
        Map<String, Instance> byId = new HashMap<>();
        instances.forEach(i -> byId.put(i.instanceId(), i));
        List<String> order = spec.instanceIds();
        RunBudget budget = new RunBudget(spec.limits());
        state.rows().forEach(r -> budget.spent(r.path("cost_usd").asDouble()));
        Set<RunState.Key> done = state.finished();
        List<Object[]> todo = new ArrayList<>();
        for (int t = 1; t <= spec.trials(); t++) {
            for (String id : order) {
                if (!done.contains(new RunState.Key(t, id))) {
                    todo.add(new Object[]{t, byId.get(id)});
                }
            }
        }
        AtomicBoolean stop = new AtomicBoolean(); // usage limit or stop: start nothing more
        List<String> limitHit = java.util.Collections.synchronizedList(new ArrayList<>());
        Object writeLock = new Object();
        int[] apiStreak = {0}; // instances in a row that ended on an unanswered model API (guarded by writeLock)

        for (int t = 1; t <= spec.trials(); t++) {
            Files.createDirectories(trialDir(runDir, t));
        }
        ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, workers));
        try (Cleanups.Registration containers = Cleanups.register(SweRunner::removeActive)) {
            List<Future<?>> futures = new ArrayList<>();
            for (Object[] item : todo) {
                int trial = (Integer) item[0];
                Instance inst = (Instance) item[1];
                futures.add(pool.submit(() -> {
                    if (stop.get() || budget.exhausted()) {
                        return null;
                    }
                    Path tdir = trialDir(runDir, trial);
                    Attempt a;
                    try {
                        a = runner.run(inst, trial, spec, env, tdir, pricing);
                    } catch (InterruptedException e) {
                        throw e;
                    } catch (Exception e) { // boundary of a worker thread: one broken instance must not end the run
                        a = Attempt.failed(inst, spec, "setup_failed", e.toString());
                    }
                    if (stop.get() && (SETUP_OUTCOMES.contains(a.result().outcome()) || JllmResult.MISSING.equals(a.result().outcome()))) {
                        return null; // stopped: its partial result is discarded
                    }
                    if (isUsageLimit(a.result(), a.stderr())) {
                        String err = a.result().error() != null ? a.result().error() : tail(a.stderr().strip(), 200);
                        limitHit.add(inst.instanceId() + ": " + err);
                        stop.set(true);
                        return null;
                    }
                    List<String> over = budget.record(inst.instanceId(), a.result());
                    synchronized (writeLock) {
                        Files.writeString(tdir.resolve("predictions.jsonl"), a.prediction().toJson() + "\n", StandardCharsets.UTF_8,
                                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                        ObjectNode row = row(inst, trial, a, over);
                        state.add(row);
                        log.accept(inst.instanceId() + " (trial " + trial + "): " + a.result().outcome() + ", " + a.patchBytes()
                                + " B patch" + (a.result().error() == null ? "" : ", " + a.result().error()));
                        // a model server that stays down would burn the whole batch at minutes per instance: stop after a streak
                        apiStreak[0] = RunState.isFinal(row) ? 0 : apiStreak[0] + 1;
                        if (apiStreak[0] >= API_DOWN_STREAK && !stop.get()) {
                            stop.set(true);
                            log.accept("model API unreachable for " + API_DOWN_STREAK + " instances in a row; run stopped: "
                                    + row.path("error").asText());
                        }
                    }
                    return null;
                }));
            }
            for (Future<?> f : futures) {
                try {
                    f.get();
                } catch (ExecutionException e) {
                    Throwable cause = e.getCause();
                    if (cause instanceof IOException io) {
                        throw io;
                    }
                    if (cause instanceof RuntimeException re) {
                        throw re;
                    }
                    throw new IllegalStateException(cause);
                }
            }
            pool.shutdown();
        } catch (InterruptedException e) {
            stop.set(true);
            pool.shutdownNow();
            removeActive();
            state.save();
            throw e;
        }
        rewritePredictions(runDir, spec.trials(), order);
        state.save();
        if (!limitHit.isEmpty()) {
            log.accept("usage limit or quota reached; run stopped: " + limitHit.get(0));
            return EXIT_USAGE_LIMIT;
        }
        return state.unfinished() == 0 ? EXIT_OK : EXIT_INCOMPLETE;
    }

    private static String tail(String s, int n) {
        return s.length() > n ? s.substring(s.length() - n) : s;
    }
}
