package org.kendar.llm.evalrunner.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.evalrunner.docker.Container;
import org.kendar.llm.evalrunner.docker.ContainerError;
import org.kendar.llm.evalrunner.docker.DockerCli;
import org.kendar.llm.evalrunner.docker.Downloads;
import org.kendar.llm.evalrunner.docker.Exec;
import org.kendar.llm.evalrunner.docker.Tar;
import org.kendar.llm.evalrunner.report.MiniScore;
import org.kendar.llm.evalrunner.report.PyJson;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/**
 * The agents other than jllm, the same for every bench ({@link AgentRun}).
 * <ul>
 *     <li>opencode: the binary (downloaded once on the runner side, SHA-256 recorded) extracted into {@code /opencode};
 *     the trial's model proxy as an Anthropic or OpenAI(-compatible) provider. The key goes to the run exec only.</li>
 *     <li>mini-SWE-agent: run in its local environment in the workspace; model a litellm name, step limit = max turns,
 *     no cost cap. Where the image has no Python of its own for it, it comes as the bundle ({@link #ensureMiniBundle}):
 *     a self-contained Python with mini-swe-agent, extracted into {@code /mini}.</li>
 * </ul>
 */
public final class Agents {

    static final String OC_DIR = "/opencode";
    static final String OC_HOME = "/opencode/home";
    static final String OC_PROMPT = "/opencode/prompt.txt";
    public static final String OC_EVENTS = "/jllm/out/opencode-events.jsonl";
    static final String ENDPOINT_ID = "endpoint";
    static final String KEY_ENV = "OPENCODE_ENDPOINT_KEY";
    public static final String DEFAULT_OPENCODE_VERSION = "latest/download";
    public static final String OPENCODE_URL = "https://github.com/sst/opencode/releases/{version}/opencode-linux-x64.tar.gz";

    static final String MINI_DIR = "/mini";
    static final String MINI_PROMPT = "/mini/task.txt";
    public static final String MINI_TRAJ = "/jllm/out/mini-traj.json";
    static final String MINI_HOME = "/mini/home";
    /** The mini of the bundle; its Python also runs the model proxy where the image has none of its own. */
    public static final String BUNDLE_MINI = "/mini/python/bin/mini";
    public static final String BUNDLE_PYTHON = "/mini/python/bin/python3";
    public static final String DEFAULT_MINI_VERSION = "latest";
    public static final String PYTHON_VERSION = "3.12.9+20250317";
    public static final URI PYTHON_URL = URI.create("https://github.com/astral-sh/python-build-standalone/releases/download/20250317/"
            + "cpython-3.12.9+20250317-x86_64-unknown-linux-gnu-install_only.tar.gz");
    /** From the release's SHA256SUMS. */
    public static final String PYTHON_SHA256 = "ef382fb88cbb41a3b0801690bd716b8a1aec07a6c6471010bcc6bd14cd575226";

    private Agents() {
    }

    private static boolean present(String s) {
        return s != null && !s.isEmpty();
    }

    static boolean templateThinking(String model) {
        String m = model.toLowerCase(Locale.ROOT);
        return m.contains("qwen") || m.contains("gemma");
    }

    static boolean anthropic(String provider) {
        return !present(provider) || "anthropic".equals(provider);
    }

    // ---- opencode

    static String modelId(String model) {
        return ENDPOINT_ID + "/" + model;
    }

    /**
     * Benchmark profile as the jllm one: file/shell tools allowed, no web, no sub-agents, no updates, no sharing; the
     * run's turns, temperature, context, output limit and thinking effort. {@code baseUrl}: the trial's model proxy.
     */
    static ObjectNode opencodeConfig(String provider, String model, String baseUrl, Tuning t) {
        ObjectNode cfg = JsonNodeFactory.instance.objectNode();
        cfg.put("$schema", "https://opencode.ai/config.json");
        cfg.put("autoupdate", false);
        cfg.put("share", "disabled");
        cfg.put("model", modelId(model));
        cfg.putObject("permission").put("edit", "allow").put("bash", "allow").put("webfetch", "deny").put("task", "deny");
        ObjectNode p = cfg.putObject("provider").putObject(ENDPOINT_ID);
        String url = baseUrl;
        if (anthropic(provider)) {
            p.put("npm", "@ai-sdk/anthropic");
            url = baseUrl.endsWith("/v1") ? baseUrl : baseUrl + "/v1";
        } else {
            p.put("npm", model.toLowerCase(Locale.ROOT).contains("gpt-") ? "@ai-sdk/openai" : "@ai-sdk/openai-compatible");
        }
        p.put("name", "endpoint");
        p.putObject("options").put("baseURL", url).put("apiKey", "{env:" + KEY_ENV + "}");
        ObjectNode m = p.putObject("models").putObject(model);
        m.put("name", model);
        m.putObject("limit").put("context", t.context()).put("output", t.maxOutput());
        ObjectNode options = m.putObject("options");
        options.put("temperature", t.temperature());
        if (!templateThinking(model) && !"off".equals(t.thinking())) {
            options.put("reasoningEffort", t.thinking());
        }
        cfg.putObject("agent").putObject("build").put("steps", t.maxTurns()).put("temperature", t.temperature());
        return cfg;
    }

    /** @param path the PATH of the commands the agent runs ({@code /opencode} is put first) */
    static Map<String, String> opencodeEnv(ObjectNode cfg, Map<String, String> keys, String path) {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("OPENCODE_CONFIG_CONTENT", PyJson.dumps(cfg));
        env.put("HOME", OC_HOME);
        env.put("XDG_CONFIG_HOME", OC_HOME + "/.config");
        env.put("XDG_DATA_HOME", OC_HOME + "/.local/share");
        env.put("XDG_CACHE_HOME", OC_HOME + "/.cache");
        env.put("OPENCODE_DISABLE_AUTOUPDATE", "1");
        env.put("LANG", "C.UTF-8");
        env.put("PYTHONDONTWRITEBYTECODE", "1");
        env.put("GIT_TERMINAL_PROMPT", "0");
        env.put("PATH", OC_DIR + ":" + path);
        env.put(KEY_ENV, keys.values().stream().filter(Agents::present).findFirst().orElse("none"));
        return env;
    }

    /** The build agent in the workspace, as upstream runs it; the prompt is read from a file (no quoting). */
    static String opencodeCommand(String model, String workdir) {
        return "cd " + Container.quote(workdir) + " && exec " + OC_DIR + "/opencode run --format json --agent build -m "
                + Container.quote(modelId(model)) + " \"$(cat " + OC_PROMPT + ")\" > " + OC_EVENTS;
    }

    public static String opencodeUrl(String version) {
        return OPENCODE_URL.replace("{version}", version);
    }

    /** The release archive (cached; a {@code latest} version is downloaded once). */
    public static Path ensureOpencode(Path cacheDir, String version) throws IOException {
        return Downloads.fetch(URI.create(opencodeUrl(version)),
                cacheDir.resolve("opencode-" + version.replace("/", "-") + "-linux-x64.tar.gz"), null);
    }

    /** Copies the release archive into the container and extracts the binary as {@code /opencode/opencode} (mode 755). */
    static void installOpencode(Container c, Path archive) {
        c.put(new Tar().dir("opencode").file("opencode/opencode.tar.gz", archive));
        Exec x = c.sh("mkdir -p /opencode/x && tar -xzf /opencode/opencode.tar.gz -C /opencode/x"
                + " && f=$(find /opencode/x -type f -name opencode | head -n 1) && test -n \"$f\""
                + " && mv \"$f\" /opencode/opencode && chmod 755 /opencode/opencode && rm -rf /opencode/x /opencode/opencode.tar.gz",
                Duration.ofMinutes(5));
        if (x.rc() == null || x.rc() != 0) {
            throw new ContainerError("no 'opencode' binary in " + archive + ": " + x.err().strip());
        }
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

    // ---- mini-SWE-agent

    /** The litellm name: Anthropic Messages or an OpenAI-compatible endpoint. */
    static String miniModel(String provider, String model) {
        return (anthropic(provider) ? "anthropic/" : "openai/") + model;
    }

    /** @param mini the mini executable: {@code mini} on the image's PATH, or {@link #BUNDLE_MINI} */
    static String miniCommand(String mini, String provider, String model, String baseUrl, Tuning t) {
        StringBuilder cmd = new StringBuilder("exec ").append(mini).append(" -y --exit-immediately -m ")
                .append(Container.quote(miniModel(provider, model)))
                .append(" -c mini.yaml -c agent.step_limit=").append(t.maxTurns()).append(" -c agent.cost_limit=0")
                .append(" -c model.model_kwargs.api_base=").append(Container.quote(baseUrl))
                .append(" -c model.model_kwargs.drop_params=true")
                .append(" -c model.model_kwargs.temperature=").append(t.temperature())
                .append(" -c model.model_kwargs.max_tokens=").append(t.maxOutput());
        if (templateThinking(model)) {
            cmd.append(" -c model.model_kwargs.extra_body.chat_template_kwargs.enable_thinking=").append(!"off".equals(t.thinking()));
        } else if (!"off".equals(t.thinking())) {
            cmd.append(" -c model.model_kwargs.reasoning_effort=").append(t.thinking());
        }
        return cmd.append(" -o ").append(MINI_TRAJ).append(" -t \"$(cat ").append(MINI_PROMPT).append(")\"").toString();
    }

    /** @param path the PATH of the commands the agent runs */
    static Map<String, String> miniEnv(String provider, Map<String, String> keys, String path) {
        Map<String, String> env = new LinkedHashMap<>(keys);
        if (!anthropic(provider)) {
            env.put("OPENAI_API_KEY", keys.values().stream().filter(Agents::present).findFirst().orElse("none"));
        }
        env.put("HOME", MINI_HOME);
        env.put("MSWEA_CONFIGURED", "true");
        env.put("MSWEA_SILENT_STARTUP", "1");
        env.put("MSWEA_COST_TRACKING", "ignore_errors");
        env.put("MSWEA_GLOBAL_CONFIG_DIR", MINI_HOME + "/cfg");
        env.put("LANG", "C.UTF-8");
        env.put("PYTHONDONTWRITEBYTECODE", "1");
        env.put("GIT_TERMINAL_PROMPT", "0");
        env.put("PATH", path);
        return env;
    }

    /**
     * The bundle in {@code cacheDir} ({@code mini-<version>-py<python>.tar.gz}, the {@code /mini} folder), built when
     * missing: the pinned Python extracted in a container of {@code image} (default bridge network, for pip), then
     * {@code pip install mini-swe-agent}.
     *
     * @param version {@code latest} or a mini-swe-agent version
     */
    public static Path ensureMiniBundle(Path cacheDir, String version, DockerCli docker, String image, Consumer<String> log)
            throws IOException {
        Path bundle = cacheDir.resolve("mini-" + version + "-py" + PYTHON_VERSION.replace('+', '-') + ".tar.gz");
        if (Files.isRegularFile(bundle) && Files.size(bundle) > 0) {
            return bundle;
        }
        Path python = Downloads.fetch(PYTHON_URL, cacheDir.resolve("cpython-" + PYTHON_VERSION.replace('+', '-')
                + "-x86_64-linux-install_only.tar.gz"), PYTHON_SHA256);
        log.accept("building the mini-SWE-agent bundle " + bundle.getFileName() + " (once)");
        Container c = new Container(docker, new DockerCli.ContainerSpec(image, Container.safeName("jllm-mini-build", version),
                "2g", 2.0, 4096, "bridge", Map.of("jllm-mini-build", "1")));
        try {
            c.start();
            c.put(new Tar().dir("mini").file("mini/python.tar.gz", python));
            String pkg = "latest".equals(version) ? "mini-swe-agent" : "mini-swe-agent==" + version;
            Exec x = c.sh("cd /mini && tar -xzf python.tar.gz && rm -f python.tar.gz"
                    + " && " + BUNDLE_PYTHON + " -m pip install --no-cache-dir --disable-pip-version-check -q " + Container.quote(pkg)
                    + " && test -x " + BUNDLE_MINI + " && tar -czf /tmp/mini-bundle.tar.gz -C / mini", Duration.ofMinutes(20));
            if (x.rc() == null || x.rc() != 0) {
                throw new ContainerError("cannot build the mini-SWE-agent bundle (" + x.rc() + "): " + x.err().strip());
            }
            Files.createDirectories(cacheDir);
            Path tmp = bundle.resolveSibling(bundle.getFileName() + ".part");
            if (!c.copyOut("/tmp/mini-bundle.tar.gz", tmp) || Files.size(tmp) == 0) {
                Files.deleteIfExists(tmp);
                throw new ContainerError("the mini-SWE-agent bundle is empty");
            }
            Files.move(tmp, bundle, StandardCopyOption.REPLACE_EXISTING);
            return bundle;
        } finally {
            c.remove();
        }
    }

    /** Copies the bundle into the container and extracts it as {@code /mini}. */
    static void installMiniBundle(Container c, Path bundle) {
        c.put(new Tar().dir("mini-bundle").file("mini-bundle/mini.tar.gz", bundle));
        Exec x = c.sh("tar -xzf /mini-bundle/mini.tar.gz -C / && rm -rf /mini-bundle", Duration.ofMinutes(10));
        if (x.rc() == null || x.rc() != 0) {
            throw new ContainerError("cannot extract the mini-SWE-agent bundle (" + x.rc() + "): " + x.err().strip());
        }
    }

    /** Steps and tokens of a trajectory (fields differ between versions: best effort). */
    static ObjectNode parseTraj(String text) {
        ObjectNode t = JsonNodeFactory.instance.objectNode();
        long steps = 0;
        Map<String, Long> tokens;
        long reasoning = 0;
        JsonNode data;
        try {
            data = PyJson.MAPPER.readTree(text);
        } catch (IOException | RuntimeException e) {
            data = null;
        }
        if (data != null && data.isObject()) {
            for (JsonNode m : data.path("messages")) {
                if ("assistant".equals(m.path("role").asText(null))) {
                    steps++;
                }
            }
            tokens = MiniScore.trajTokens(data);
            reasoning = MiniScore.trajThinking(data);
        } else {
            tokens = MiniScore.trajTokens(JsonNodeFactory.instance.objectNode());
        }
        t.put("input", tokens.get("input"));
        t.put("output", tokens.get("output"));
        t.put("cache_read", tokens.get("cache_read"));
        t.put("cache_creation", tokens.get("cache_creation"));
        t.put("reasoning", reasoning);
        t.put("steps", steps);
        return t;
    }
}
