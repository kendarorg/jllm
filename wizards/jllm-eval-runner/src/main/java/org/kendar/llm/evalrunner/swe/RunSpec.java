package org.kendar.llm.evalrunner.swe;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.evalrunner.agent.AgentRun;
import org.kendar.llm.evalrunner.agent.Tuning;
import org.kendar.llm.evalrunner.run.Limits;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;

/**
 * What a run is: the parameters that fix its result. Stored in {@code run.json} {@code spec}; a resume must not change
 * them.
 *
 * @param thinking   off|minimal|low|medium|high (as harness-bench: {@link Tuning})
 * @param fake       null, gold, noop or edits
 * @param backend    container, or host (fake runs on a local fixture only)
 * @param source     host backend: clone source, {@code {repo}} = owner/name
 * @param network    container backend: docker network (closed: internal, model endpoint only; open: optional, default bridge)
 * @param net        closed: no route out except the model endpoint; open: full internet, not isolated
 * @param systemPromptFile   appended to the system prompt (host path); copied into the container
 * @param systemPromptSha256 of that file, fixed at the start: a resume must see the same text
 * @param keyEnv     extra names of environment variables handed to the CLI
 * @param agent      jllm, opencode or mini ({@link AgentRun}): same instances, container, prompt, limits and scoring
 * @param agentVersion opencode: the release ({@code latest/download} or {@code download/vX.Y.Z}); mini: the
 *                   mini-swe-agent version ({@code latest} or X.Y.Z); null for jllm
 * @param maxOutput  output tokens per model call, at most
 * @param context    context window given to the agent, in tokens
 * @param maxModelLen the model's maximum length (prompt plus output of a call)
 * @param modelVersion    recorded with the run
 * @param reasoningParser recorded with the run
 * @param serverThinking  recorded with the run: on, off or unknown
 */
public record RunSpec(List<String> instanceIds, String dataset, String split, int trials, String provider, String model,
                      String baseUrl, String thinking, int maxTurns, int timeout, Double maxTaskCost, Double maxRunCost,
                      String fake, String backend, String source, String network, String net, String memory, double cpus,
                      String xmx, String systemPromptFile, String systemPromptSha256, List<String> keyEnv, String agent,
                      String agentVersion, int maxOutput, int context, double temperature, int maxModelLen, String modelVersion,
                      String reasoningParser, String serverThinking) {

    public static final String DEFAULT_DATASET = "MariusHobbhahn/swe-bench-verified-mini";
    public static final String DEFAULT_SPLIT = "test";
    public static final int DEFAULT_MAX_TURNS = Tuning.DEFAULT_MAX_TURNS;
    public static final int DEFAULT_TIMEOUT = 1800;
    public static final String DEFAULT_SOURCE = "https://github.com/{repo}.git";
    public static final List<String> THINKING_LEVELS = Tuning.THINKING_LEVELS;
    public static final List<String> AGENTS = AgentRun.AGENTS;

    public RunSpec {
        instanceIds = List.copyOf(instanceIds);
        keyEnv = List.copyOf(keyEnv);
        if (!AGENTS.contains(agent)) {
            throw new IllegalArgumentException("unknown agent '" + agent + "': " + String.join(", ", AGENTS));
        }
        if (!"jllm".equals(agent) && fake != null) {
            throw new IllegalArgumentException("fake runs are of the jllm harness: no --fake with --agent " + agent);
        }
        if (trials < 1) {
            throw new IllegalArgumentException("trials must be at least 1");
        }
        if (fake != null && trials != 1) {
            throw new IllegalArgumentException("fake runs have one trial: the fake provider is deterministic");
        }
        if (!THINKING_LEVELS.contains(thinking)) {
            throw new IllegalArgumentException("unknown thinking '" + thinking + "': " + String.join(", ", THINKING_LEVELS));
        }
        if (!"container".equals(backend) && !"host".equals(backend)) {
            throw new IllegalArgumentException("unknown backend '" + backend + "'");
        }
        if ("host".equals(backend) && fake == null) {
            throw new IllegalArgumentException("a run with a real model needs the container backend: the host has no jail");
        }
        if (!"closed".equals(net) && !"open".equals(net)) {
            throw new IllegalArgumentException("unknown net '" + net + "': closed or open");
        }
        if ("container".equals(backend) && fake == null && "closed".equals(net) && (network == null || network.isEmpty())) {
            throw new IllegalArgumentException("a closed-network run with a real model needs --network: an internal docker network "
                    + "where only the model endpoint is reachable (or --net open)");
        }
    }

    /** A fake or minimal spec with the defaults of everything else. */
    public static RunSpec of(List<String> ids, String fake) {
        return new RunSpec(ids, DEFAULT_DATASET, DEFAULT_SPLIT, 1, null, null, null, Tuning.DEFAULT_THINKING, DEFAULT_MAX_TURNS,
                DEFAULT_TIMEOUT, null, null, fake, "container", DEFAULT_SOURCE, null, "closed", "4g", 2.0, "1g", null, null, List.of(),
                "jllm", null, Tuning.DEFAULT_MAX_OUTPUT, Tuning.DEFAULT_CONTEXT, Tuning.DEFAULT_TEMPERATURE, Tuning.DEFAULT_CONTEXT,
                "unknown", "unknown", "unknown");
    }

    /** The model settings of the agent run, as harness-bench's. */
    public Tuning tuning() {
        return new Tuning(maxTurns, thinking, maxOutput, context, temperature, maxModelLen);
    }

    public boolean capped() {
        return maxTaskCost != null || maxRunCost != null;
    }

    public Limits limits() {
        return new Limits(maxTurns, timeout, maxTaskCost, maxRunCost);
    }

    public String networkMode() {
        if (fake != null) {
            return "none";
        }
        return "open".equals(net) ? "open (internet reachable, not isolated)" : "model-endpoint-only";
    }

    /** Docker network of the agent container; null: {@code --network none}. */
    public String containerNetwork() {
        if (fake != null) {
            return null;
        }
        return "open".equals(net) ? (network == null || network.isEmpty() ? "bridge" : network) : network;
    }

    public ObjectNode toJson() {
        ObjectNode o = JsonNodeFactory.instance.objectNode();
        ArrayNode ids = o.putArray("instance_ids");
        instanceIds.forEach(ids::add);
        o.put("dataset", dataset);
        o.put("split", split);
        o.put("trials", trials);
        o.put("provider", provider);
        o.put("model", model);
        o.put("base_url", baseUrl);
        o.put("thinking", thinking);
        o.put("max_turns", maxTurns);
        o.put("timeout", timeout);
        o.put("max_task_cost", maxTaskCost);
        o.put("max_run_cost", maxRunCost);
        o.put("fake", fake);
        o.put("backend", backend);
        o.put("source", source);
        o.put("network", network);
        o.put("net", net);
        o.put("memory", memory);
        o.put("cpus", cpus);
        o.put("xmx", xmx);
        o.put("system_prompt_file", systemPromptFile);
        o.put("system_prompt_sha256", systemPromptSha256);
        ArrayNode keys = o.putArray("key_env");
        keyEnv.forEach(keys::add);
        o.put("agent", agent);
        o.put("agent_version", agentVersion);
        o.put("max_output", maxOutput);
        o.put("context", context);
        o.put("temperature", temperature);
        o.put("max_model_len", maxModelLen);
        o.put("model_version", modelVersion);
        o.put("reasoning_parser", reasoningParser);
        o.put("server_thinking", serverThinking);
        return o;
    }

    /** The spec of a {@code run.json}; missing fields take their defaults. */
    public static RunSpec fromJson(JsonNode d) {
        List<String> ids = new ArrayList<>();
        d.path("instance_ids").forEach(x -> ids.add(x.asText()));
        List<String> keys = new ArrayList<>();
        d.path("key_env").forEach(x -> keys.add(x.asText()));
        return new RunSpec(ids, text(d, "dataset", DEFAULT_DATASET), text(d, "split", DEFAULT_SPLIT), d.path("trials").asInt(1),
                text(d, "provider", null), text(d, "model", null), text(d, "base_url", null), text(d, "thinking", Tuning.DEFAULT_THINKING),
                d.path("max_turns").asInt(DEFAULT_MAX_TURNS), d.path("timeout").asInt(DEFAULT_TIMEOUT),
                number(d, "max_task_cost"), number(d, "max_run_cost"), text(d, "fake", null), text(d, "backend", "container"),
                text(d, "source", DEFAULT_SOURCE), text(d, "network", null), text(d, "net", "closed"), text(d, "memory", "4g"),
                d.path("cpus").asDouble(2.0), text(d, "xmx", "1g"), text(d, "system_prompt_file", null),
                text(d, "system_prompt_sha256", null), keys, text(d, "agent", "jllm"), text(d, "agent_version", null),
                d.path("max_output").asInt(Tuning.DEFAULT_MAX_OUTPUT), d.path("context").asInt(Tuning.DEFAULT_CONTEXT),
                d.path("temperature").asDouble(Tuning.DEFAULT_TEMPERATURE),
                d.path("max_model_len").asInt(d.path("context").asInt(Tuning.DEFAULT_CONTEXT)), text(d, "model_version", "unknown"),
                text(d, "reasoning_parser", "unknown"), text(d, "server_thinking", "unknown"));
    }

    private static String text(JsonNode d, String field, String otherwise) {
        JsonNode v = d.get(field);
        return v == null || v.isNull() ? otherwise : v.asText();
    }

    private static Double number(JsonNode d, String field) {
        JsonNode v = d.get(field);
        return v == null || v.isNull() ? null : v.asDouble();
    }

    /** Names of the parameters that differ. */
    public List<String> mismatches(RunSpec other) {
        ObjectNode a = toJson();
        ObjectNode b = other.toJson();
        List<String> out = new ArrayList<>();
        for (Iterator<String> it = a.fieldNames(); it.hasNext(); ) {
            String k = it.next();
            if (!Objects.equals(a.get(k), b.get(k))) {
                out.add(k);
            }
        }
        return out;
    }
}
