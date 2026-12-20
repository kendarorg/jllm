package org.kendar.llm.evalrunner.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.evalrunner.docker.Container;
import org.kendar.llm.evalrunner.report.MiniScore;
import org.kendar.llm.evalrunner.report.PyJson;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * The other agents of a task, in the same container with the same prompt, workspace, limits and grader as the jllm run.
 * <ul>
 *     <li>opencode: the binary (downloaded once on the runner side, SHA-256 recorded) extracted into {@code /opencode};
 *     opencode's native provider ({@code anthropic/<model>}, key from the environment) or, with a base URL, any
 *     OpenAI-compatible endpoint. The key goes to the run exec only.</li>
 *     <li>mini-SWE-agent: installed in a derived image, run in its local environment (cwd {@code /workspace}); model a
 *     litellm name, step limit = max turns, no cost cap.</li>
 * </ul>
 */
public final class Agents {

    static final String OC_DIR = "/opencode";
    static final String OC_HOME = "/opencode/home";
    static final String OC_PROMPT = "/opencode/prompt.txt";
    static final String OC_EVENTS = "/jllm/out/opencode-events.jsonl";
    static final String ENDPOINT_ID = "endpoint";
    static final String KEY_ENV = "OPENCODE_ENDPOINT_KEY";
    public static final String DEFAULT_OPENCODE_VERSION = "latest/download";

    static final String MINI_PROMPT = "/mini/task.txt";
    static final String MINI_TRAJ = "/jllm/out/mini-traj.json";
    static final String MINI_HOME = "/mini/home";

    private Agents() {
    }

    // ---- opencode

    static String modelId(String model) {
        return ENDPOINT_ID + "/" + model;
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

    static Map<String, String> opencodeEnv(ObjectNode cfg, Map<String, String> keys) {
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
        env.put("PATH", OC_DIR + ":/usr/local/bin:/usr/bin:/bin");
        env.put(KEY_ENV, keys.values().stream().findFirst().orElse("none"));
        return env;
    }

    /** The build agent in the workspace, as upstream runs it; the prompt is read from a file (no quoting). */
    static String opencodeCommand(String model) {
        return "exec " + OC_DIR + "/opencode run --format json --agent build --dir /workspace -m " + Container.quote(modelId(model))
                + " \"$(cat " + OC_PROMPT + ")\" > " + OC_EVENTS;
    }

    // ---- mini-SWE-agent

    /** The litellm name: Anthropic Messages or an OpenAI-compatible endpoint. */
    static String miniModel(String provider, String model) {
        return (anthropic(provider) ? "anthropic/" : "openai/") + model;
    }

    static String miniCommand(String provider, String model, String baseUrl, Tuning t) {
        StringBuilder cmd = new StringBuilder("exec mini -y --exit-immediately -m ").append(Container.quote(miniModel(provider, model)))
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

    static Map<String, String> miniEnv(String provider, Map<String, String> keys) {
        Map<String, String> env = new LinkedHashMap<>(keys);
        if (!anthropic(provider)) {
            env.put("OPENAI_API_KEY", keys.values().stream().findFirst().orElse("none"));
        }
        env.put("HOME", MINI_HOME);
        env.put("MSWEA_CONFIGURED", "true");
        env.put("MSWEA_SILENT_STARTUP", "1");
        env.put("MSWEA_COST_TRACKING", "ignore_errors");
        env.put("MSWEA_GLOBAL_CONFIG_DIR", MINI_HOME + "/cfg");
        env.put("LANG", "C.UTF-8");
        env.put("PYTHONDONTWRITEBYTECODE", "1");
        env.put("GIT_TERMINAL_PROMPT", "0");
        env.put("PATH", "/usr/local/bin:/usr/bin:/bin");
        return env;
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
