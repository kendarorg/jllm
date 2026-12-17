package org.kendar.llm.evalrunner.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.evalrunner.docker.Container;
import org.kendar.llm.evalrunner.report.MiniScore;
import org.kendar.llm.evalrunner.report.PyJson;

import java.io.IOException;
import java.util.LinkedHashMap;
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

    static String modelId(String provider, String model, String baseUrl) {
        return present(baseUrl) ? ENDPOINT_ID + "/" + model : (present(provider) ? provider : "anthropic") + "/" + model;
    }

    private static boolean present(String s) {
        return s != null && !s.isEmpty();
    }

    /** Benchmark profile as the jllm one: file/shell tools allowed, no web, no sub-agents, no updates, no sharing. */
    static ObjectNode opencodeConfig(String provider, String model, String baseUrl) {
        ObjectNode cfg = JsonNodeFactory.instance.objectNode();
        cfg.put("$schema", "https://opencode.ai/config.json");
        cfg.put("autoupdate", false);
        cfg.put("share", "disabled");
        cfg.put("model", modelId(provider, model, baseUrl));
        cfg.putObject("permission").put("edit", "allow").put("bash", "allow").put("webfetch", "deny").put("task", "deny");
        if (present(baseUrl)) {
            ObjectNode p = cfg.putObject("provider").putObject(ENDPOINT_ID);
            p.put("npm", "@ai-sdk/openai-compatible");
            p.put("name", "endpoint");
            p.putObject("options").put("baseURL", baseUrl).put("apiKey", "{env:" + KEY_ENV + "}");
            ObjectNode m = p.putObject("models").putObject(model);
            m.put("name", model);
            m.putObject("limit").put("context", 131072).put("output", 16384);
        }
        return cfg;
    }

    static Map<String, String> opencodeEnv(ObjectNode cfg, Map<String, String> keys, String baseUrl) {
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
        if (present(baseUrl)) {
            env.put(KEY_ENV, keys.values().stream().findFirst().orElse("none"));
        } else {
            env.putAll(keys);
        }
        return env;
    }

    /** The prompt is read from a file (no quoting, no command-line size limit). */
    static String opencodeCommand(String provider, String model, String baseUrl) {
        return "exec " + OC_DIR + "/opencode run --format json -m '" + modelId(provider, model, baseUrl) + "' \"$(cat " + OC_PROMPT
                + ")\" > " + OC_EVENTS;
    }

    // ---- mini-SWE-agent

    static String miniModel(String provider, String model) {
        return model.contains("/") ? model : (present(provider) ? provider : "anthropic") + "/" + model;
    }

    static String miniCommand(String provider, String model, int maxTurns, String baseUrl) {
        return "exec mini -y --exit-immediately -m " + Container.quote(miniModel(provider, model))
                + " -c mini.yaml -c agent.step_limit=" + maxTurns + " -c agent.cost_limit=0"
                + (present(baseUrl) ? " -c model.model_kwargs.api_base=" + Container.quote(baseUrl) : "")
                + " -o " + MINI_TRAJ + " -t \"$(cat " + MINI_PROMPT + ")\"";
    }

    static Map<String, String> miniEnv(Map<String, String> keys) {
        Map<String, String> env = new LinkedHashMap<>(keys);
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
        } else {
            tokens = MiniScore.trajTokens(JsonNodeFactory.instance.objectNode());
        }
        t.put("input", tokens.get("input"));
        t.put("output", tokens.get("output"));
        t.put("cache_read", tokens.get("cache_read"));
        t.put("cache_creation", tokens.get("cache_creation"));
        t.put("steps", steps);
        return t;
    }
}
