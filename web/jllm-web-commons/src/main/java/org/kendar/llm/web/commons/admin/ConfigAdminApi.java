package org.kendar.llm.web.commons.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.HarnessConfig;
import org.kendar.llm.harness.auth.UserLimits;
import org.kendar.llm.harness.settings.AgentSettings;
import org.kendar.llm.harness.settings.ExecutionSettings;
import org.kendar.llm.harness.settings.EnvReferences;
import org.kendar.llm.harness.settings.InstructionRepository;
import org.kendar.llm.harness.settings.SettingsSink;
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
import java.util.Optional;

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

    private final StoredProviders providers;

    private final StoredLimits limits;

    private final SettingsSink sink;

    public ConfigAdminApi(VirtualConfigProvider provider, SettingsSink sink) {
        this.provider = provider;
        this.providers = new StoredProviders(provider, sink);
        this.limits = new StoredLimits(provider, sink);
        this.sink = sink;
    }

    /** The sections of the settings document an administrator edits through the settings sink. */
    private static final List<String> STORED = List.of(StoredProviders.PROVIDERS, StoredProviders.DEFAULT_PROVIDER,
            StoredLimits.EXECUTION, StoredLimits.LOOP);

    // ---- settings document

    /**
     * The global settings document with the {@code providers}, {@code defaultProvider}, {@code execution} and
     * {@code loop} in effect (the sections stored in the sink over the document).
     */
    public JsonNode settings() {
        return limits.overlay(providers.overlay(provider.settingsDocument()));
    }

    /**
     * Replaces the settings as a whole: {@code providers}, {@code defaultProvider}, {@code execution} and {@code loop}
     * go to the settings sink (as {@link ProviderAdminApi} and the limits editor store them), the rest to the global
     * settings document. All or nothing: everything is checked first, and when a write fails the document and the
     * sections are put back as they were.
     */
    public JsonNode putSettings(JsonNode body) {
        if (body == null || !body.isObject()) throw new ApiException(400, "The settings must be a JSON object");
        ObjectNode doc = (ObjectNode) body;
        try {
            EnvReferences.check(body, provider.envAllow());
            StoredProviders.check(doc);
            StoredLimits.check(doc);
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, e.getMessage());
        }
        ObjectNode rest = doc.deepCopy();
        STORED.forEach(rest::remove);
        atomically(true, () -> {
            provider.putSettings(rest);
            providers.putFrom(doc);
            limits.putFrom(doc);
        });
        return settings();
    }

    /**
     * Runs {@code writes} all or nothing: on a failure the global document (when {@code document}) and the stored
     * sections are put back as they were, and the failure is rethrown (an {@link IllegalArgumentException} as 400).
     */
    private void atomically(boolean document, Runnable writes) {
        JsonNode oldDoc = document ? provider.settingsDocument().deepCopy() : null;
        Map<String, Optional<JsonNode>> oldSections = new LinkedHashMap<>();
        for (String s : STORED) oldSections.put(s, sink.get(s));
        try {
            writes.run();
        } catch (RuntimeException e) { // boundary: the earlier writes are undone, then the failure goes on
            restore(oldDoc, oldSections, e);
            if (e instanceof IllegalArgumentException) throw new ApiException(400, e.getMessage());
            throw e;
        }
    }

    private void restore(JsonNode oldDoc, Map<String, Optional<JsonNode>> oldSections, RuntimeException cause) {
        try {
            if (oldDoc != null) provider.putSettings(oldDoc);
        } catch (RuntimeException r) { // boundary: the first failure is the one reported
            cause.addSuppressed(r);
            log.error("The settings document could not be restored after a failed write", r);
        }
        oldSections.forEach((name, value) -> {
            try {
                Optional<JsonNode> now = sink.get(name);
                if (value.isPresent() && !value.equals(now)) sink.put(name, value.get());
                else if (value.isEmpty() && now.isPresent()) sink.remove(name);
            } catch (RuntimeException r) { // boundary: the first failure is the one reported
                cause.addSuppressed(r);
                log.error("The stored section '{}' could not be restored after a failed write", name, r);
            }
        });
    }

    // ---- limits (a few settings with their own editor)

    /**
     * {@code GET /api/admin/config/limits}: what is in effect for {@code execution.subAgentTimeoutSeconds},
     * {@code execution.subAgentBatchTimeoutSeconds} and {@code loop.turnExtension} (the stored sections over the
     * settings document; {@code null} = not set, the default applies), plus the defaults and the maximums.
     */
    public Map<String, Object> limits() {
        JsonNode ex = limits.section(StoredLimits.EXECUTION);
        JsonNode te = limits.section(StoredLimits.LOOP).path("turnExtension");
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
     * {@code PUT /api/admin/config/limits}: sets the limits; an absent key is kept, {@code null} removes the value (the
     * default applies again). Timeouts are 1..86400 seconds, {@code maxExtensions} 1..100,
     * {@code maxTurnsPerExtension} 1..1000, {@code enabled} a boolean. They are stored in the {@code execution} and
     * {@code loop} sections of the settings sink. The harness reads them at each run, so a change
     * applies to the next run without a restart. Users may override them ({@link UserLimits}). Every change is logged.
     */
    public Map<String, Object> putLimits(JsonNode body) {
        if (body == null || !body.isObject()) throw new ApiException(400, "The limits must be a JSON object");
        for (String k : iterable(body.fieldNames())) {
            if (!List.of("subAgentTimeoutSeconds", "subAgentBatchTimeoutSeconds", "turnExtension").contains(k)) {
                throw new ApiException(400, "Unknown limit '" + k + "'");
            }
        }
        ObjectNode ex = null;
        if (body.has("subAgentTimeoutSeconds") || body.has("subAgentBatchTimeoutSeconds")) {
            ex = limits.section(StoredLimits.EXECUTION);
            apply(body, "subAgentTimeoutSeconds", ex, "execution.subAgentTimeoutSeconds", MAX_TIMEOUT_SECONDS);
            apply(body, "subAgentBatchTimeoutSeconds", ex, "execution.subAgentBatchTimeoutSeconds", MAX_TIMEOUT_SECONDS);
        }
        ObjectNode loop = null;
        if (body.has("turnExtension")) {
            JsonNode t = body.get("turnExtension");
            loop = limits.section(StoredLimits.LOOP);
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
        }
        ObjectNode newEx = ex;
        ObjectNode newLoop = loop;
        atomically(false, () -> {
            if (newEx != null) limits.put(StoredLimits.EXECUTION, newEx);
            if (newLoop != null) limits.put(StoredLimits.LOOP, newLoop);
        });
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
