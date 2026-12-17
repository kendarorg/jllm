package org.kendar.llm.setup.group;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.setup.SetupException;
import org.kendar.llm.setup.draft.DraftService;
import org.kendar.llm.setup.draft.WizardChoices;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Group 0: the interface, where apply writes, the security level, the auth mode and the global Docker cleanup. Level
 * and auth mode are wizard choices; the cleanup goes to {@code sandbox.docker.cleanup} of the settings sections.
 */
public final class StartGroup {

    static final List<String> UI = List.of("web", "cli");
    static final List<String> STORE_KINDS = List.of("directory", "sql");
    static final List<String> LEVELS = List.of("quick", "standard", "hardened");
    static final List<String> AUTH_MODES = List.of("password", "oidc", "both");

    public ObjectNode get(DraftService drafts) {
        WizardChoices choices = drafts.choices().orElse(null);
        ObjectNode out = Fields.MAPPER.createObjectNode();
        out.put("ui", choices != null && choices.ui() != null ? choices.ui() : "web");
        WizardChoices.Store store = choices == null ? null : choices.store();
        ObjectNode storeNode = out.putObject("store");
        storeNode.put("kind", store != null && store.kind() != null ? store.kind() : "directory");
        storeNode.put("directory", store == null ? null : store.directory());
        out.put("level", choices != null && choices.level() != null ? choices.level() : "standard");
        out.put("authMode", choices != null && choices.authMode() != null ? choices.authMode() : "password");
        out.set("commandMcpToRemove", Fields.MAPPER.valueToTree(
                "web".equals(out.get("ui").asText()) ? IntegrationGroup.commandServerNames(
                        drafts.sections().get("mcpServers")) : List.of()));
        ObjectNode oidc = out.putObject("oidc");
        WizardChoices.Oidc o = choices == null ? null : choices.oidc();
        oidc.put("issuer", o == null ? null : o.issuer());
        oidc.put("clientId", o == null ? null : o.clientId());
        oidc.put("publicUrl", o == null ? null : o.publicUrl());
        JsonNode cleanup = Fields.MAPPER.valueToTree(drafts.sections()).at("/sandbox/docker/cleanup");
        ObjectNode cleanupNode = out.putObject("cleanup");
        cleanupNode.put("idleMinutes", cleanup.path("idleMinutes").isInt() ? cleanup.path("idleMinutes").asInt() : null);
        cleanupNode.put("retentionDays", cleanup.path("retentionDays").isInt() ? cleanup.path("retentionDays").asInt() : null);
        return out;
    }

    /** Saves the group; returns the command-line MCP servers removed because the interface is web. */
    public List<String> put(DraftService drafts, JsonNode body) {
        ObjectNode in = Fields.object(body, "The start settings");
        String ui = oneOf("Interface", Fields.text(in, "ui"), UI);
        ObjectNode store = Fields.object(in.get("store"), "The store target");
        WizardChoices.Store target = store(store);
        String level = oneOf("Security level", Fields.text(in, "level"), LEVELS);
        boolean web = "web".equals(ui);
        String authMode = web ? oneOf("Auth mode", Fields.text(in, "authMode"), AUTH_MODES) : null;
        WizardChoices.Oidc oidc = web && (authMode.equals("oidc") || authMode.equals("both")) ? oidc(in) : null;
        Integer idle = positiveOrNull(in.get("cleanup"), "idleMinutes", 1);
        Integer retention = positiveOrNull(in.get("cleanup"), "retentionDays", 0);

        WizardChoices previous = drafts.choices().orElse(null);
        String pluginDir = previous == null ? null : previous.pluginDir();
        Map<String, JsonNode> sections = new LinkedHashMap<>(drafts.sections());
        withCleanup(sections, idle, retention);
        List<String> removed = List.of();
        if (web) {
            removed = IntegrationGroup.commandServerNames(sections.get("mcpServers"));
            JsonNode kept = IntegrationGroup.withoutCommandServers(sections.get("mcpServers"));
            if (kept.isEmpty()) {
                sections.remove("mcpServers");
            } else {
                sections.put("mcpServers", kept);
            }
        }
        drafts.save(sections);
        drafts.saveChoices(new WizardChoices(ui, target, level, authMode, oidc, pluginDir));
        return removed;
    }

    private static WizardChoices.Store store(ObjectNode store) {
        String kind = oneOf("Store target", Fields.text(store, "kind"), STORE_KINDS);
        if ("sql".equals(kind)) {
            return new WizardChoices.Store(kind, null);
        }
        String directory = Fields.text(store, "directory");
        if (directory == null) {
            throw SetupException.badRequest("Choose the folder where jllm settings are written");
        }
        return new WizardChoices.Store(kind, Path.of(directory).toAbsolutePath().normalize().toString());
    }

    private static WizardChoices.Oidc oidc(ObjectNode in) {
        ObjectNode node = Fields.object(in.get("oidc"), "The OIDC settings");
        String issuer = Fields.text(node, "issuer");
        String clientId = Fields.text(node, "clientId");
        String publicUrl = Fields.text(node, "publicUrl");
        if (issuer == null || clientId == null || publicUrl == null) {
            throw SetupException.badRequest("OIDC needs an issuer, a client id and the public URL of jllm");
        }
        Fields.httpUrl("OIDC issuer", issuer);
        Fields.httpUrl("Public URL", publicUrl);
        return new WizardChoices.Oidc(issuer, clientId, publicUrl);
    }

    private static Integer positiveOrNull(JsonNode cleanup, String field, int min) {
        JsonNode value = cleanup == null ? null : cleanup.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isInt() || value.asInt() < min) {
            throw SetupException.badRequest("Cleanup '" + field + "' must be a whole number of at least " + min);
        }
        return value.asInt();
    }

    /** Sets or clears the two cleanup values, keeping the other keys of {@code sandbox.docker.cleanup}. */
    static void withCleanup(Map<String, JsonNode> sections, Integer idle, Integer retention) {
        ObjectNode sandbox = sections.get("sandbox") instanceof ObjectNode s ? s.deepCopy() : Fields.MAPPER.createObjectNode();
        ObjectNode docker = sandbox.get("docker") instanceof ObjectNode d ? d : sandbox.putObject("docker");
        ObjectNode cleanup = docker.get("cleanup") instanceof ObjectNode c ? c : docker.putObject("cleanup");
        setOrRemove(cleanup, "idleMinutes", idle);
        setOrRemove(cleanup, "retentionDays", retention);
        if (cleanup.isEmpty()) {
            docker.remove("cleanup");
        }
        if (docker.isEmpty()) {
            sandbox.remove("docker");
        }
        if (sandbox.isEmpty()) {
            sections.remove("sandbox");
        } else {
            sections.put("sandbox", sandbox);
        }
    }

    private static void setOrRemove(ObjectNode node, String field, Integer value) {
        if (value == null) {
            node.remove(field);
        } else {
            node.put(field, value);
        }
    }

    private static String oneOf(String what, String value, List<String> allowed) {
        if (value == null || !allowed.contains(value)) {
            throw SetupException.badRequest(what + " must be one of " + String.join(", ", allowed));
        }
        return value;
    }
}
