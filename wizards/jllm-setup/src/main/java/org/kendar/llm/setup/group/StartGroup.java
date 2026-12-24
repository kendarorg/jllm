package org.kendar.llm.setup.group;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.setup.SetupException;
import org.kendar.llm.setup.draft.DraftService;
import org.kendar.llm.setup.draft.WizardChoices;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Group 0: the interface, where apply writes, the security level, the auth mode and the global Docker cleanup. Level
 * and auth mode are wizard choices; the cleanup goes to {@code sandbox.docker.cleanup} of the settings sections.
 */
public final class StartGroup {

    static final List<String> UI = List.of("web", "cli");
    static final List<String> STORE_KINDS = List.of("directory", "sql");
    static final List<String> LEVELS = List.of("quick", "standard", "hardened");
    /** The command line has no hardened level: it is a single-user tool on the user's own machine. */
    static final List<String> CLI_LEVELS = List.of("quick", "standard");
    static final List<String> HARDENED_DENY = List.of("bash(rm -rf .*)", "write_file(.*\\.env)", "web_download");
    /** The hardened configuration guide, relative to the jllm documentation. */
    public static final String HARDENED_GUIDE = "docs/enterprise/hardened-config.md";
    static final List<String> AUTH_MODES = List.of("password", "oidc", "both");
    private static final Pattern CLIENT_ID = Pattern.compile("[A-Za-z0-9._~:@/+=-]{1,255}");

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
        out.put("saved", choices != null && choices.ui() != null && store != null && store.kind() != null);
        out.put("guide", HARDENED_GUIDE);
        boolean web = "web".equals(out.get("ui").asText());
        out.put("targetPath", store == null || store.directory() == null ? null
                : web ? Path.of(store.directory()).resolve("webauth").toString()
                : Path.of(store.directory()).resolve("settings.json").toString());
        out.set("commandMcpKept", Fields.MAPPER.valueToTree(
                web ? IntegrationGroup.commandServerNames(drafts.sections().get("mcpServers")) : List.of()));
        ObjectNode oidc = out.putObject("oidc");
        WizardChoices.Oidc o = choices == null ? null : choices.oidc();
        oidc.put("issuer", o == null ? null : o.issuer());
        oidc.put("clientId", o == null ? null : o.clientId());
        oidc.put("publicUrl", o == null ? null : o.publicUrl());
        JsonNode cleanup = Fields.MAPPER.valueToTree(drafts.sections()).at("/sandbox/docker/cleanup");
        ObjectNode cleanupNode = out.putObject("cleanup");
        cleanupNode.put("idleMinutes", cleanup.path("idleMinutes").isInt() ? cleanup.path("idleMinutes").asInt() : null);
        cleanupNode.put("retentionDays", cleanup.path("retentionDays").isInt() ? cleanup.path("retentionDays").asInt() : null);
        cleanupNode.put("keepImages", cleanup.path("keepImages").isInt() ? cleanup.path("keepImages").asInt() : null);
        cleanupNode.put("maxWorkspaceMb", bytesToMb(cleanup.path("maxWorkspaceBytes")));
        cleanupNode.put("maxImageMb", bytesToMb(cleanup.path("maxImageBytes")));
        return out;
    }

    /**
     * Saves the group. The hardened level fills in the settings of the hardened configuration guide that the draft
     * does not set yet; values already set are kept, and the review step flags the weaker ones.
     */
    public void put(DraftService drafts, JsonNode body) {
        ObjectNode in = Fields.object(body, "The start settings");
        String ui = oneOf("Interface", Fields.text(in, "ui"), UI);
        boolean web = "web".equals(ui);
        WizardChoices previous = drafts.choices().orElse(WizardChoices.NONE);
        ObjectNode store = Fields.object(in.get("store"), "The store target");
        WizardChoices.Store target = store(store, previous.store());
        if (!web && "sql".equals(target.kind())) {
            throw SetupException.badRequest("The command line reads files only: choose a folder as the store");
        }
        String level = oneOf("Security level", Fields.text(in, "level"), web ? LEVELS : CLI_LEVELS);
        String authMode = web ? oneOf("Auth mode", Fields.text(in, "authMode"), AUTH_MODES) : null;
        WizardChoices.Oidc oidc = web && (authMode.equals("oidc") || authMode.equals("both")) ? oidc(in) : null;
        Integer idle = positiveOrNull(in.get("cleanup"), "idleMinutes", 1);
        Integer retention = positiveOrNull(in.get("cleanup"), "retentionDays", 0);
        Integer keepImages = positiveOrNull(in.get("cleanup"), "keepImages", 0);
        Integer maxWorkspaceMb = positiveOrNull(in.get("cleanup"), "maxWorkspaceMb", 0);
        Integer maxImageMb = positiveOrNull(in.get("cleanup"), "maxImageMb", 0);

        Map<String, JsonNode> sections = new LinkedHashMap<>(drafts.sections());
        withCleanup(sections, idle, retention, keepImages, mbToBytes(maxWorkspaceMb), mbToBytes(maxImageMb));
        if ("hardened".equals(level)) {
            hardened(sections);
        }
        drafts.save(sections);
        drafts.saveChoices(previous.withStart(ui, target, level, authMode, oidc));
    }

    /** The settings document of the hardened configuration guide, each value only where the draft has none. */
    public static void hardened(Map<String, JsonNode> sections) {
        ObjectNode sandbox = sections.get("sandbox") instanceof ObjectNode s ? s.deepCopy() : Fields.MAPPER.createObjectNode();
        ObjectNode docker = sandbox.get("docker") instanceof ObjectNode d ? d : sandbox.putObject("docker");
        putIfAbsent(docker, "profile", "hardened");
        putIfAbsent(docker, "scope", "chat");
        putIfAbsent(docker, "network", "none");
        if (!docker.has("allowInsecure")) {
            docker.put("allowInsecure", false);
        }
        putIfAbsent(docker, "memory", "512m");
        putIfAbsent(docker, "cpus", "1.0");
        if (!docker.has("pidsLimit")) {
            docker.put("pidsLimit", 128);
        }
        putIfAbsent(docker, "user", "1000:1000");
        ObjectNode cleanup = docker.get("cleanup") instanceof ObjectNode c ? c : docker.putObject("cleanup");
        if (!cleanup.has("idleMinutes")) {
            cleanup.put("idleMinutes", 30);
        }
        putIfAbsent(cleanup, "action", "backup-remove");
        if (!cleanup.has("retentionDays")) {
            cleanup.put("retentionDays", 14);
        }
        sections.put("sandbox", sandbox);

        ObjectNode webSection = sections.get("web") instanceof ObjectNode w ? w.deepCopy() : Fields.MAPPER.createObjectNode();
        if (!webSection.has("blockLocalHost")) {
            webSection.put("blockLocalHost", true);
        }
        sections.put("web", webSection);

        ObjectNode permissions = sections.get("permissions") instanceof ObjectNode p ? p.deepCopy() : Fields.MAPPER.createObjectNode();
        ArrayNode deny = permissions.get("deny") instanceof ArrayNode a ? a : permissions.putArray("deny");
        for (String rule : HARDENED_DENY) {
            boolean present = false;
            for (JsonNode existing : deny) {
                present |= rule.equals(existing.asText());
            }
            if (!present) {
                deny.add(rule);
            }
        }
        sections.put("permissions", permissions);
    }

    private static void putIfAbsent(ObjectNode node, String field, String value) {
        if (!node.hasNonNull(field) || node.get(field).asText().isBlank()) {
            node.put(field, value);
        }
    }

    private static WizardChoices.Store store(ObjectNode store, WizardChoices.Store previous) {
        String kind = oneOf("Store target", Fields.text(store, "kind"), STORE_KINDS);
        String jdbcUrl = previous == null ? null : previous.jdbcUrl();
        if ("sql".equals(kind)) {
            return new WizardChoices.Store(kind, null, jdbcUrl);
        }
        String directory = Fields.text(store, "directory");
        if (directory == null) {
            throw SetupException.badRequest("Choose the folder where jllm settings are written");
        }
        return new WizardChoices.Store(kind, Path.of(directory).toAbsolutePath().normalize().toString(), jdbcUrl);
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
        // the client id goes into the start command and scripts as it is
        if (!CLIENT_ID.matcher(clientId).matches()) {
            throw SetupException.badRequest("The OIDC client id is 1 to 255 of letters, digits and . _ ~ : @ / + = -");
        }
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

    /** The MB shown in the wizard form for a bytes value stored under {@code cleanup}; null when unset or not a number. */
    private static Long bytesToMb(JsonNode bytes) {
        return bytes.isIntegralNumber() ? bytes.asLong() / (1024 * 1024) : null;
    }

    /** The bytes stored under {@code cleanup} for an MB value typed into the wizard form; null when unset. */
    private static Long mbToBytes(Integer mb) {
        return mb == null ? null : mb * 1024L * 1024L;
    }

    /** Sets or clears the wizard's cleanup values, keeping the other keys of {@code sandbox.docker.cleanup}. */
    static void withCleanup(Map<String, JsonNode> sections, Integer idle, Integer retention, Integer keepImages,
                             Long maxWorkspaceBytes, Long maxImageBytes) {
        ObjectNode sandbox = sections.get("sandbox") instanceof ObjectNode s ? s.deepCopy() : Fields.MAPPER.createObjectNode();
        ObjectNode docker = sandbox.get("docker") instanceof ObjectNode d ? d : sandbox.putObject("docker");
        ObjectNode cleanup = docker.get("cleanup") instanceof ObjectNode c ? c : docker.putObject("cleanup");
        setOrRemove(cleanup, "idleMinutes", idle);
        setOrRemove(cleanup, "retentionDays", retention);
        setOrRemove(cleanup, "keepImages", keepImages);
        setOrRemove(cleanup, "maxWorkspaceBytes", maxWorkspaceBytes);
        setOrRemove(cleanup, "maxImageBytes", maxImageBytes);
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

    private static void setOrRemove(ObjectNode node, String field, Long value) {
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
