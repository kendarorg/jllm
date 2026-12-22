package org.kendar.llm.evalrunner.swe;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.evalrunner.docker.Container;
import org.kendar.llm.evalrunner.docker.ContainerError;
import org.kendar.llm.evalrunner.docker.DockerCli;
import org.kendar.llm.evalrunner.docker.Downloads;
import org.kendar.llm.evalrunner.docker.Exec;
import org.kendar.llm.evalrunner.docker.Tar;
import org.kendar.llm.evalrunner.job.Cleanups;
import org.kendar.llm.evalrunner.job.JobManager;
import org.kendar.llm.evalrunner.report.DatasetIds;
import org.kendar.llm.evalrunner.report.PyJson;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * opencode (public coding agent) on SWE-bench instances, inside the official instance containers. Same arrangement as
 * the jllm run: one container per instance ({@code /testbed} at {@code base_commit}), history stripped, the issue text
 * as the only prompt, {@code git diff} as the prediction, scored later by the official harness. The agent binary is
 * downloaded once on the runner side (its SHA-256 recorded), copied in as the release archive and extracted there.
 * <pre>
 *     /opencode/opencode      the agent binary (Linux x64)
 *     /opencode/home/         empty home (XDG dirs below it), so no user configuration is read
 *     /opencode/prompt.txt    the issue text
 *     /jllm/out/              exec logs
 * </pre>
 * The model is any OpenAI-compatible endpoint, declared through {@code OPENCODE_CONFIG_CONTENT}; a key is given to the
 * run exec only and is never written to a file. As a step: {@code opencode-swe --out DIR --id ID... --dataset D --model M
 * --base-url URL [options]}, writes {@code OUT/preds.json} and {@code OUT/run.json}; exit 1 when an instance has no
 * prediction (setup failed: a rerun tries it again).
 */
public final class OpenCode implements JobManager.Step {

    public static final String NAME = "opencode-swe";
    public static final String URL = "https://github.com/sst/opencode/releases/{version}/opencode-linux-x64.tar.gz";
    static final String OC_DIR = "/opencode";
    static final String HOME_DIR = "/opencode/home";
    static final String PROMPT_FILE = "/opencode/prompt.txt";
    static final String EVENTS_FILE = "/jllm/out/opencode-events.jsonl";
    static final String PROVIDER_ID = "endpoint";
    public static final String KEY_ENV = "OPENCODE_ENDPOINT_KEY";

    /**
     * @param network  open by default: the model endpoint is on the LAN and opencode may fetch its provider package
     * @param maxTurns the agent's step limit ({@code agent.build.steps}), as the max turns of the other SWE-bench runs
     */
    public record Spec(String model, String baseUrl, int context, int maxOutput, int timeout, String memory, double cpus,
                       String network, String version, int maxTurns) {

        ObjectNode toJson() {
            ObjectNode o = JsonNodeFactory.instance.objectNode();
            o.put("model", model);
            o.put("base_url", baseUrl);
            o.put("context", context);
            o.put("max_output", maxOutput);
            o.put("timeout", timeout);
            o.put("memory", memory);
            o.put("cpus", cpus);
            o.put("network", network);
            o.put("version", version);
            o.put("max_turns", maxTurns);
            return o;
        }
    }

    /** Dataset rows of ids, in the order of the ids. */
    @FunctionalInterface
    interface Rows {
        List<ObjectNode> select(String dataset, String split, List<String> ids) throws IOException;
    }

    private final Path repo;
    private final Function<Map<String, String>, DockerCli> dockers;
    private final Rows rows;

    public OpenCode(Path repo) {
        this(repo, DockerCli::of, (d, s, ids) -> new DatasetIds(repo.resolve("eval").resolve("results")).select(d, s, ids, null));
    }

    OpenCode(Path repo, Function<Map<String, String>, DockerCli> dockers, Rows rows) {
        this.repo = repo;
        this.dockers = dockers;
        this.rows = rows;
    }

    @Override
    public String name() {
        return NAME;
    }

    public static String releaseUrl(String version) {
        return URL.replace("{version}", version);
    }

    /** Benchmark profile: every file/shell tool allowed, no web, no sub-agents (as the jllm profile), no updates, no sharing. */
    static ObjectNode config(Spec spec) {
        ObjectNode o = JsonNodeFactory.instance.objectNode();
        o.put("$schema", "https://opencode.ai/config.json");
        o.put("autoupdate", false);
        o.put("share", "disabled");
        o.put("model", PROVIDER_ID + "/" + spec.model());
        o.putObject("permission").put("edit", "allow").put("bash", "allow").put("webfetch", "deny").put("task", "deny");
        ObjectNode p = o.putObject("provider").putObject(PROVIDER_ID);
        p.put("npm", "@ai-sdk/openai-compatible");
        p.put("name", "endpoint");
        p.putObject("options").put("baseURL", spec.baseUrl()).put("apiKey", "{env:" + KEY_ENV + "}");
        ObjectNode m = p.putObject("models").putObject(spec.model());
        m.put("name", spec.model());
        m.putObject("limit").put("context", spec.context()).put("output", spec.maxOutput());
        o.putObject("agent").putObject("build").put("steps", spec.maxTurns());
        return o;
    }

    static Map<String, String> runEnv(Spec spec, String key) {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("OPENCODE_CONFIG_CONTENT", PyJson.dumps(config(spec)));
        env.put(KEY_ENV, key == null || key.isEmpty() ? "none" : key);
        env.put("HOME", HOME_DIR);
        env.put("XDG_CONFIG_HOME", HOME_DIR + "/.config");
        env.put("XDG_DATA_HOME", HOME_DIR + "/.local/share");
        env.put("XDG_CACHE_HOME", HOME_DIR + "/.cache");
        env.put("OPENCODE_DISABLE_AUTOUPDATE", "1");
        env.put("PATH", OC_DIR + ":" + SweRunner.CONDA_PATH + ":" + SweRunner.BASE_PATH);
        return env;
    }

    /** The agent call: the issue is read from a file (no quoting, no command-line size limit). */
    static String command(Spec spec) {
        return "cd " + SweRunner.REPO_DIR + " && " + OC_DIR + "/opencode run --format json -m "
                + Container.quote(PROVIDER_ID + "/" + spec.model()) + " \"$(cat " + PROMPT_FILE + ")\" > " + EVENTS_FILE;
    }

    /**
     * Tokens and steps from {@code opencode run --format json} (one JSON event per line; {@code step-finish} parts carry
     * the token counts). Best effort: unknown lines are skipped.
     */
    public static ObjectNode parseEvents(String text) {
        long[] t = new long[6]; // input, output, reasoning, cache_read, cache_creation, steps
        for (String line : text.split("\n", -1)) {
            JsonNode ev;
            try {
                ev = PyJson.MAPPER.readTree(line);
            } catch (IOException e) {
                continue;
            }
            JsonNode part = ev != null && ev.isObject() ? ev.get("part") : null;
            if (part == null || !part.isObject() || !"step-finish".equals(part.path("type").asText(null))) {
                continue;
            }
            JsonNode tok = part.path("tokens");
            JsonNode cache = tok.path("cache");
            t[5]++;
            t[0] += tok.path("input").asLong(0);
            t[1] += tok.path("output").asLong(0);
            t[2] += tok.path("reasoning").asLong(0);
            t[3] += cache.path("read").asLong(0);
            t[4] += cache.path("write").asLong(0);
        }
        ObjectNode o = JsonNodeFactory.instance.objectNode();
        o.put("input", t[0]);
        o.put("output", t[1]);
        o.put("reasoning", t[2]);
        o.put("cache_read", t[3]);
        o.put("cache_creation", t[4]);
        o.put("steps", t[5]);
        return o;
    }

    /** The release archive (cached; a {@code latest} version is downloaded once) and its SHA-256. */
    public static Path ensureArchive(Path cacheDir, String version) throws IOException {
        return Downloads.fetch(URI.create(releaseUrl(version)),
                cacheDir.resolve("opencode-" + version.replace("/", "-") + "-linux-x64.tar.gz"), null);
    }

    /** Copies the release archive into the container and extracts the binary as {@code /opencode/opencode} (mode 755). */
    public static void installBinary(Container c, Path archive) {
        c.put(new Tar().dir("opencode").file("opencode/opencode.tar.gz", archive));
        Exec x = c.sh("mkdir -p /opencode/x && tar -xzf /opencode/opencode.tar.gz -C /opencode/x"
                + " && f=$(find /opencode/x -type f -name opencode | head -n 1) && test -n \"$f\""
                + " && mv \"$f\" /opencode/opencode && chmod 755 /opencode/opencode && rm -rf /opencode/x /opencode/opencode.tar.gz",
                Duration.ofMinutes(5));
        if (x.rc() == null || x.rc() != 0) {
            throw new ContainerError("no 'opencode' binary in " + archive + ": " + x.err().strip());
        }
    }

    private static void write(Path dir, String name, String data) throws IOException {
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(name), data, StandardCharsets.UTF_8);
    }

    /** Runs the agent on one instance; writes {@code <out>/<id>/} (patch.diff, events, tokens.json); returns the row. */
    static ObjectNode runInstance(DockerCli docker, Instance inst, Spec spec, Path archive, String key, Path out, String tag) {
        Path d = out.resolve(inst.instanceId());
        ObjectNode row = JsonNodeFactory.instance.objectNode();
        row.put("instance_id", inst.instanceId());
        row.put("outcome", "setup_failed");
        row.put("patch", "");
        Container c = null;
        Cleanups.Registration cleanup = null;
        try {
            c = new Container(docker, new DockerCli.ContainerSpec(SweRunner.ensureImage(docker, inst.instanceId()),
                    Container.safeName("opencode", tag, inst.instanceId()), spec.memory(), spec.cpus(), 4096, spec.network(),
                    Map.of("jllm-swe", "1")));
            cleanup = Cleanups.register(c::remove);
            c.start();
            c.put(new Tar().dir("jllm").dir("jllm/out").dir("opencode").dir("opencode/home")
                    .file("opencode/prompt.txt", inst.problemStatement().getBytes(StandardCharsets.UTF_8)));
            installBinary(c, archive);
            History.Git git = History.containerGit(c, SweRunner.REPO_DIR);
            String anchor = History.strip(git);
            History.check(git, inst.baseCommit());
            Exec r = c.sh(command(spec), runEnv(spec, key), Duration.ofSeconds(spec.timeout()), SweRunner.REPO_DIR, "root");
            row.put("outcome", r.rc() == null ? "timeout" : r.rc() == 0 ? "completed" : "exit_" + r.rc());
            if (r.rc() == null) {
                c.sh("pkill -f /opencode/opencode || true", Duration.ofSeconds(30));
            }
            byte[] ev = c.read(EVENTS_FILE);
            String events = ev == null ? "" : new String(ev, StandardCharsets.UTF_8);
            ObjectNode tokens = parseEvents(events);
            row.set("tokens", tokens);
            row.put("patch", History.diff(git, anchor));
            write(d, "opencode-events.jsonl", events);
            write(d, "stderr.txt", r.err());
            write(d, "patch.diff", row.get("patch").asText());
            write(d, "tokens.json", PyJson.dumps(tokens));
        } catch (RuntimeException | IOException e) {
            String msg = e.getMessage() == null ? e.toString() : e.getMessage();
            row.put("error", msg.length() > 500 ? msg.substring(0, 500) : msg);
            try {
                write(d, "error.txt", msg);
            } catch (IOException ignored) {
                // the row carries the error
            }
        } finally {
            if (cleanup != null) {
                cleanup.close();
            }
            if (c != null) {
                try {
                    c.remove();
                } catch (RuntimeException ignored) {
                    // best effort
                }
            }
        }
        return row;
    }

    /** Runs the instances ({@code workers} at a time), skipping those already in {@code preds.json}; writes {@code preds.json}. */
    static ObjectNode runBatch(DockerCli docker, Spec spec, List<Instance> instances, Path out, String key, int workers, Path cacheDir,
                               Consumer<String> log) throws IOException, InterruptedException {
        docker.connect();
        Path archive = ensureArchive(cacheDir, spec.version());
        String digest = Downloads.sha256(archive);
        Path predsFile = out.resolve("preds.json");
        ObjectNode preds = Files.isRegularFile(predsFile) ? (ObjectNode) PyJson.read(predsFile) : JsonNodeFactory.instance.objectNode();
        List<Instance> todo = instances.stream().filter(i -> !preds.has(i.instanceId())).toList();
        String tag = out.getParent().getFileName() + "-" + out.getFileName();
        ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, workers));
        try {
            List<Future<ObjectNode>> futures = new ArrayList<>();
            for (Instance inst : todo) {
                futures.add(pool.submit(() -> runInstance(docker, inst, spec, archive, key, out, tag)));
            }
            for (Future<ObjectNode> f : futures) {
                ObjectNode row;
                try {
                    row = f.get();
                } catch (java.util.concurrent.ExecutionException e) {
                    throw new IllegalStateException(e.getCause());
                }
                log.accept(row.get("instance_id").asText() + ": " + row.get("outcome").asText() + " ("
                        + row.get("patch").asText().length() + " B patch)" + (row.has("error") ? " " + row.get("error").asText() : ""));
                if ("setup_failed".equals(row.get("outcome").asText())) {
                    continue; // not recorded: a rerun tries it again
                }
                ObjectNode p = preds.putObject(row.get("instance_id").asText());
                p.put("model_patch", row.get("patch").asText());
                p.put("outcome", row.get("outcome").asText());
                Files.writeString(predsFile, PyJson.dumps(preds, 1), StandardCharsets.UTF_8);
            }
        } finally {
            pool.shutdownNow();
        }
        ObjectNode run = JsonNodeFactory.instance.objectNode();
        run.put("agent", "opencode");
        run.set("spec", spec.toJson());
        run.put("opencode_sha256", digest);
        Files.writeString(out.resolve("run.json"), PyJson.dumps(run, 1), StandardCharsets.UTF_8);
        return preds;
    }

    @Override
    public int run(JobManager.JobContext job, List<String> args, Map<String, String> env) throws Exception {
        Map<String, String> o = new LinkedHashMap<>();
        List<String> ids = new ArrayList<>();
        for (int i = 0; i + 1 < args.size(); i += 2) {
            if ("--id".equals(args.get(i))) {
                ids.add(args.get(i + 1));
            } else {
                o.put(args.get(i).substring(2), args.get(i + 1));
            }
        }
        for (String required : List.of("out", "dataset", "model", "base-url")) {
            if (!o.containsKey(required)) {
                job.log("error: the following arguments are required: --" + required);
                return 2;
            }
        }
        if (ids.isEmpty()) {
            job.log("error: the following arguments are required: --id");
            return 2;
        }
        Spec spec = new Spec(o.get("model"), o.get("base-url"), Integer.parseInt(o.getOrDefault("context", "131072")),
                Integer.parseInt(o.getOrDefault("max-output", "16384")), Integer.parseInt(o.getOrDefault("timeout", "7200")),
                o.getOrDefault("memory", "4g"), Double.parseDouble(o.getOrDefault("cpus", "2")), o.getOrDefault("network", "bridge"),
                o.getOrDefault("version", "latest/download"), Integer.parseInt(o.getOrDefault("max-turns", "150")));
        Path out = Path.of(o.get("out")).toAbsolutePath().normalize();
        Files.createDirectories(out);
        List<Instance> instances = new ArrayList<>();
        try {
            for (ObjectNode r : rows.select(o.get("dataset"), o.getOrDefault("split", "test"), ids)) {
                instances.add(Instance.of(r));
            }
        } catch (IllegalArgumentException e) {
            job.log("ERROR: " + e.getMessage());
            return 1;
        }
        Path cache = o.containsKey("cache-dir") ? Path.of(o.get("cache-dir")) : repo.resolve("eval").resolve("results").resolve("_cache");
        ObjectNode preds;
        try {
            preds = runBatch(dockers.apply(env), spec, instances, out, env.getOrDefault(KEY_ENV, ""),
                    Integer.parseInt(o.getOrDefault("workers", "2")), cache, job::log);
        } catch (ContainerError | IOException e) {
            job.log("ERROR: " + e.getMessage());
            return 1;
        }
        List<String> missing = ids.stream().filter(i -> !preds.has(i)).toList();
        if (!missing.isEmpty()) {
            job.log("WARN: no prediction for " + String.join(", ", missing) + " (setup failed; rerun with --resume)");
        }
        return missing.isEmpty() ? 0 : 1;
    }
}
