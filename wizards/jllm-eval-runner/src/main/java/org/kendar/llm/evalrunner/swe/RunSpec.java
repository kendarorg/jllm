package org.kendar.llm.evalrunner.swe;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.evalrunner.run.Limits;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;

/**
 * What a run is: the parameters that fix its result. Stored in {@code run.json} {@code spec}; a resume must not change
 * them.
 *
 * @param thinking   minimal|low|medium|high; null: the provider's own default
 * @param fake       null, gold, noop or edits
 * @param backend    container, or host (fake runs on a local fixture only)
 * @param source     host backend: clone source, {@code {repo}} = owner/name
 * @param network    container backend: docker network (closed: internal, model endpoint only; open: optional, default bridge)
 * @param net        closed: no route out except the model endpoint; open: full internet, not isolated
 * @param systemPromptFile   appended to the system prompt (host path); copied into the container
 * @param systemPromptSha256 of that file, fixed at the start: a resume must see the same text
 * @param keyEnv     extra names of environment variables handed to the CLI
 */
public record RunSpec(List<String> instanceIds, String dataset, String split, int trials, String provider, String model,
                      String baseUrl, String thinking, int maxTurns, int timeout, Double maxTaskCost, Double maxRunCost,
                      String fake, String backend, String source, String network, String net, String memory, double cpus,
                      String xmx, String systemPromptFile, String systemPromptSha256, List<String> keyEnv) {

    public static final String DEFAULT_DATASET = "MariusHobbhahn/swe-bench-verified-mini";
    public static final String DEFAULT_SPLIT = "test";
    public static final int DEFAULT_MAX_TURNS = 150;
    public static final int DEFAULT_TIMEOUT = 1800;
    public static final String DEFAULT_SOURCE = "https://github.com/{repo}.git";
    public static final List<String> THINKING_LEVELS = List.of("minimal", "low", "medium", "high");

    public RunSpec {
        instanceIds = List.copyOf(instanceIds);
        keyEnv = List.copyOf(keyEnv);
        if (trials < 1) {
            throw new IllegalArgumentException("trials must be at least 1");
        }
        if (fake != null && trials != 1) {
            throw new IllegalArgumentException("fake runs have one trial: the fake provider is deterministic");
        }
        if (thinking != null && !THINKING_LEVELS.contains(thinking)) {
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
        return new RunSpec(ids, DEFAULT_DATASET, DEFAULT_SPLIT, 1, null, null, null, null, DEFAULT_MAX_TURNS, DEFAULT_TIMEOUT,
                null, null, fake, "container", DEFAULT_SOURCE, null, "closed", "4g", 2.0, "1g", null, null, List.of());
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
        return o;
    }

    /** The spec of a {@code run.json}; missing fields take their defaults. */
    public static RunSpec fromJson(JsonNode d) {
        List<String> ids = new ArrayList<>();
        d.path("instance_ids").forEach(x -> ids.add(x.asText()));
        List<String> keys = new ArrayList<>();
        d.path("key_env").forEach(x -> keys.add(x.asText()));
        return new RunSpec(ids, text(d, "dataset", DEFAULT_DATASET), text(d, "split", DEFAULT_SPLIT), d.path("trials").asInt(1),
                text(d, "provider", null), text(d, "model", null), text(d, "base_url", null), text(d, "thinking", null),
                d.path("max_turns").asInt(DEFAULT_MAX_TURNS), d.path("timeout").asInt(DEFAULT_TIMEOUT),
                number(d, "max_task_cost"), number(d, "max_run_cost"), text(d, "fake", null), text(d, "backend", "container"),
                text(d, "source", DEFAULT_SOURCE), text(d, "network", null), text(d, "net", "closed"), text(d, "memory", "4g"),
                d.path("cpus").asDouble(2.0), text(d, "xmx", "1g"), text(d, "system_prompt_file", null),
                text(d, "system_prompt_sha256", null), keys);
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
