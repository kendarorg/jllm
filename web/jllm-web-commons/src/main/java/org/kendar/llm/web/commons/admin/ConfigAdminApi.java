package org.kendar.llm.web.commons.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.HarnessConfig;
import org.kendar.llm.harness.auth.UserLimits;
import org.kendar.llm.harness.settings.AgentSettings;
import org.kendar.llm.harness.settings.ExecutionSettings;
import org.kendar.llm.harness.settings.InstructionRepository;
import org.kendar.llm.harness.settings.VirtualConfigProvider;
import org.kendar.llm.web.commons.Api;
import org.kendar.llm.web.commons.ApiException;
import org.kendar.llm.web.commons.Reply;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Administration of the virtual configuration: the settings document, the instructions (system prompt, global, role
 * and user) and the agents. Only admins get here ({@code /api/admin/**}). Nothing that names a file is accepted: a
 * prompt file, a skill path or instruction files are refused with 400.
 */
public class ConfigAdminApi {

    private static final ObjectMapper MAPPER = new ObjectMapper().disable(SerializationFeature.FAIL_ON_EMPTY_BEANS);

    private static final Logger log = LoggerFactory.getLogger(ConfigAdminApi.class);
    static final int MAX_TIMEOUT_SECONDS = UserLimits.MAX_TIMEOUT_SECONDS;
    static final int MAX_EXTENSIONS = UserLimits.MAX_EXTENSIONS;
    static final int MAX_TURNS_PER_EXTENSION = UserLimits.MAX_TURNS_PER_EXTENSION;

    private final VirtualConfigProvider provider;

    public ConfigAdminApi(VirtualConfigProvider provider) {
        this.provider = provider;
    }

    // ---- settings document

    public JsonNode settings() {
        return provider.settingsDocument();
    }

    public JsonNode putSettings(JsonNode body) {
        if (body == null || !body.isObject()) throw new ApiException(400, "The settings must be a JSON object");
        try {
            provider.putSettings(body);
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, e.getMessage());
        }
        return provider.settingsDocument();
    }

    // ---- limits (a few settings of the document with their own editor)

    /**
     * {@code GET /api/admin/config/limits}: what the settings document stores for
     * {@code execution.subAgentTimeoutSeconds}, {@code execution.subAgentBatchTimeoutSeconds} and
     * {@code loop.turnExtension} ({@code null} = not set, the default applies), plus the defaults and the maximums.
     */
    public Map<String, Object> limits() {
        JsonNode doc = provider.settingsDocument();
        JsonNode ex = doc.path("execution");
        JsonNode te = doc.path("loop").path("turnExtension");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("subAgentTimeoutSeconds", intOrNull(ex.get("subAgentTimeoutSeconds")));
        out.put("subAgentBatchTimeoutSeconds", intOrNull(ex.get("subAgentBatchTimeoutSeconds")));
        Map<String, Object> ext = new LinkedHashMap<>();
        ext.put("enabled", te.hasNonNull("enabled") ? te.get("enabled").asBoolean() : null);
        ext.put("maxExtensions", intOrNull(te.get("maxExtensions")));
        ext.put("maxTurnsPerExtension", intOrNull(te.get("maxTurnsPerExtension")));
        out.put("turnExtension", ext);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("subAgentTimeoutSeconds", ExecutionSettings.DEFAULT_SUB_AGENT_TIMEOUT_SECONDS);
        d.put("subAgentBatchTimeoutSeconds", ExecutionSettings.DEFAULT_SUB_AGENT_BATCH_TIMEOUT_SECONDS);
        d.put("turnExtension", Map.of("enabled", false,
                "maxExtensions", HarnessConfig.TurnExtension.DEFAULT_MAX_EXTENSIONS,
                "maxTurnsPerExtension", HarnessConfig.TurnExtension.DEFAULT_MAX_TURNS_PER_EXTENSION));
        out.put("defaults", d);
        out.put("maximums", Map.of("timeoutSeconds", MAX_TIMEOUT_SECONDS, "maxExtensions", MAX_EXTENSIONS,
                "maxTurnsPerExtension", MAX_TURNS_PER_EXTENSION));
        return out;
    }

    /**
     * {@code PUT /api/admin/config/limits}: sets the limits; an absent key is kept, {@code null} removes the stored
     * value (the default applies again). Timeouts are 1..86400 seconds, {@code maxExtensions} 1..100,
     * {@code maxTurnsPerExtension} 1..1000, {@code enabled} a boolean. The harness reads them at each run, so a change
     * applies to the next run without a restart. Users may override them ({@link UserLimits}). Every change is logged.
     */
    public Map<String, Object> putLimits(JsonNode body) {
        if (body == null || !body.isObject()) throw new ApiException(400, "The limits must be a JSON object");
        for (String k : iterable(body.fieldNames())) {
            if (!List.of("subAgentTimeoutSeconds", "subAgentBatchTimeoutSeconds", "turnExtension").contains(k)) {
                throw new ApiException(400, "Unknown limit '" + k + "'");
            }
        }
        JsonNode cur = provider.settingsDocument();
        ObjectNode doc = cur != null && cur.isObject() ? (ObjectNode) cur.deepCopy()
                : JsonNodeFactory.instance.objectNode();
        if (body.has("subAgentTimeoutSeconds") || body.has("subAgentBatchTimeoutSeconds")) {
            ObjectNode ex = child(doc, "execution");
            apply(body, "subAgentTimeoutSeconds", ex, "execution.subAgentTimeoutSeconds", MAX_TIMEOUT_SECONDS);
            apply(body, "subAgentBatchTimeoutSeconds", ex, "execution.subAgentBatchTimeoutSeconds", MAX_TIMEOUT_SECONDS);
            if (ex.isEmpty()) doc.remove("execution");
        }
        if (body.has("turnExtension")) {
            JsonNode t = body.get("turnExtension");
            ObjectNode loop = child(doc, "loop");
            if (t.isNull()) {
                loop.remove("turnExtension");
            } else if (!t.isObject()) {
                throw new ApiException(400, "loop.turnExtension must be an object");
            } else {
                for (String k : iterable(t.fieldNames())) {
                    if (!List.of("enabled", "maxExtensions", "maxTurnsPerExtension").contains(k)) {
                        throw new ApiException(400, "Unknown limit 'turnExtension." + k + "'");
                    }
                }
                ObjectNode te = child(loop, "turnExtension");
                if (t.has("enabled")) {
                    JsonNode v = t.get("enabled");
                    if (v.isNull()) te.remove("enabled");
                    else if (v.isBoolean()) te.set("enabled", v);
                    else throw new ApiException(400, "loop.turnExtension.enabled must be true or false");
                }
                apply(t, "maxExtensions", te, "loop.turnExtension.maxExtensions", MAX_EXTENSIONS);
                apply(t, "maxTurnsPerExtension", te, "loop.turnExtension.maxTurnsPerExtension", MAX_TURNS_PER_EXTENSION);
                if (te.isEmpty()) loop.remove("turnExtension");
            }
            if (loop.isEmpty()) doc.remove("loop");
        }
        try {
            provider.putSettings(doc);
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, e.getMessage());
        }
        log.info("Admin changed the harness limits: {} (they apply from the next run)", body);
        return limits();
    }

    private static Iterable<String> iterable(java.util.Iterator<String> it) {
        return () -> it;
    }

    private static ObjectNode child(ObjectNode parent, String name) {
        JsonNode n = parent.get(name);
        if (n instanceof ObjectNode o) return o;
        if (n != null && !n.isNull()) throw new ApiException(400, "The stored '" + name + "' is not an object");
        return parent.putObject(name);
    }

    /** Copies {@code key} of {@code from} into {@code to} when present: a whole number in 1..max, or null to remove. */
    private static void apply(JsonNode from, String key, ObjectNode to, String label, int max) {
        if (!from.has(key)) return;
        JsonNode v = from.get(key);
        if (v.isNull()) {
            to.remove(key);
            return;
        }
        if (!v.isIntegralNumber() || !v.canConvertToInt() || v.asInt() < 1 || v.asInt() > max) {
            throw new ApiException(400, label + " must be a whole number from 1 to " + max);
        }
        to.set(key, v);
    }

    private static Integer intOrNull(JsonNode n) {
        return n != null && n.isIntegralNumber() ? n.asInt() : null;
    }

    // ---- instructions

    private static InstructionRepository.Scope scope(String s) {
        try {
            return InstructionRepository.Scope.valueOf(s == null ? "" : s.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, "Scope: system, global, role or user");
        }
    }

    private static Map<String, Object> row(InstructionRepository.Instruction i) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("scope", i.scope().name().toLowerCase(Locale.ROOT));
        m.put("owner", i.owner());
        m.put("name", i.name());
        m.put("content", i.content());
        return m;
    }

    /** The instructions of a scope (and owner, for role and user). */
    public List<Map<String, Object>> instructionList(String scope, String owner) {
        var sc = scope(scope);
        try {
            InstructionRepository.checkOwner(sc, owner);
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, e.getMessage());
        }
        return provider.instructions().list(sc, owner).stream().map(ConfigAdminApi::row).toList();
    }

    public Map<String, Object> instruction(String scope, String owner, String name) {
        var sc = scope(scope);
        return provider.instructions().find(sc, owner, name).map(ConfigAdminApi::row)
                .orElseThrow(() -> new ApiException(404, "Unknown instruction " + scope + "/" + name));
    }

    public Reply<Map<String, Object>> putInstruction(String scope, String owner, String name, Map<String, Object> body) {
        var sc = scope(scope);
        boolean existed = provider.instructions().find(sc, owner, name).isPresent();
        try {
            var written = provider.instructions().write(sc, owner, name, Api.text(body, "content"));
            return Reply.status(existed ? 200 : 201, row(written));
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, e.getMessage());
        }
    }

    public void deleteInstruction(String scope, String owner, String name) {
        var sc = scope(scope);
        if (!provider.instructions().delete(sc, owner, name)) {
            throw new ApiException(404, "Unknown instruction " + scope + "/" + name);
        }
    }

    // ---- agents

    private static Map<String, Object> row(AgentSettings a) {
        return MAPPER.convertValue(a, new com.fasterxml.jackson.core.type.TypeReference<LinkedHashMap<String, Object>>() {
        });
    }

    public List<Map<String, Object>> agentList() {
        return provider.agents().all().stream().map(ConfigAdminApi::row).toList();
    }

    public Map<String, Object> agent(String name) {
        return provider.agents().find(name).map(ConfigAdminApi::row)
                .orElseThrow(() -> new ApiException(404, "Unknown agent " + name));
    }

    public Reply<Map<String, Object>> putAgent(String name, Map<String, Object> body) {
        Map<String, Object> doc = new LinkedHashMap<>(body == null ? Map.of() : body);
        doc.put("name", name);
        AgentSettings agent;
        try {
            agent = MAPPER.convertValue(doc, AgentSettings.class);
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, "Not an agent: " + e.getMessage());
        }
        boolean existed = provider.agents().find(name).isPresent();
        try {
            return Reply.status(existed ? 200 : 201, row(provider.agents().write(agent)));
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, e.getMessage());
        }
    }

    public void deleteAgent(String name) {
        if (!provider.agents().delete(name)) throw new ApiException(404, "Unknown agent " + name);
    }
}
