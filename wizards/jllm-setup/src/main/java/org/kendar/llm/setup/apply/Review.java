package org.kendar.llm.setup.apply;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.identity.User;
import org.kendar.llm.harness.settings.FileSettingsSink;
import org.kendar.llm.setup.draft.DraftService;
import org.kendar.llm.setup.draft.WizardChoices;
import org.kendar.llm.setup.group.IntegrationGroup;
import org.kendar.llm.setup.group.Secrets;
import org.kendar.llm.web.commons.admin.ImageSettings;
import org.kendar.llm.web.sql.Database;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Group 7 review: what apply would change against the current target, and the settings that need an explicit confirm
 * before apply. Which settings are flagged depends on the security level:
 * <ul>
 *     <li>quick: only that the level is for testing, plus what apply would change on its own (dropped settings,
 *     literal secrets);</li>
 *     <li>standard: as quick, plus the settings weaker than jllm's own defaults (plain-http Docker, role cleanup);</li>
 *     <li>hardened: every setting weaker than the hardened configuration guide.</li>
 * </ul>
 */
public final class Review {

    public record Warning(String id, String message) {
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Set<String> WEAK_KINDS = Set.of("none", "shared-local", "docker-open");

    private Review() {
    }

    /** @param sql the SQL connection to compare against, for a SQL target; null to skip the comparison */
    public static ObjectNode build(DraftService drafts, Applier.Request sql) {
        WizardChoices choices = drafts.choices().orElse(null);
        Target target = Target.of(choices);
        ObjectNode out = MAPPER.createObjectNode();
        ObjectNode targetNode = out.putObject("target");
        targetNode.put("kind", target.sql() ? "sql" : "files");
        targetNode.put("description", target.describe());
        out.put("applied", drafts.meta().map(meta -> meta.applied()).orElse(false));

        Map<String, JsonNode> sections = drafts.sections();
        Map<String, JsonNode> roles = draftRoles(drafts, target);
        Map<String, JsonNode> users = target.web() ? files(drafts.usersDir()) : Map.of();

        Path current = null;
        Path exported = null;
        try {
            if (!target.sql()) {
                current = target.root();
            } else if (sql != null && sql.jdbcUrl() != null && !sql.jdbcUrl().isBlank()) {
                exported = Files.createTempDirectory("jllm-setup-review");
                try (Database db = Applier.open(sql)) {
                    Applier.exportSql(db, exported.resolve("x"));
                }
                current = exported.resolve("x");
            }
            out.put("diffAvailable", current != null);
            if (current == null) {
                out.putNull("sections");
                out.putNull("roles");
                out.putNull("users");
                out.putNull("skills");
            } else {
                out.set("sections", diff(currentSections(current.resolve(target.settingsName())), written(sections, target)));
                out.set("roles", diff(files(current.resolve(Target.PERMISSIONS)), roles));
                out.set("users", diff(files(current.resolve(Target.USERS)), users));
                out.set("skills", target.web() ? skills(current.resolve(Applier.SKILLS), sections.get("skills")) : null);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read the current SQL content", e);
        } finally {
            if (exported != null) {
                Applier.deleteTree(exported);
            }
        }
        ArrayNode warnings = out.putArray("warnings");
        warnings(drafts).forEach(w -> warnings.addObject()
                .put("id", w.id())
                .put("message", w.message()));
        out.set("notes", MAPPER.valueToTree(notes(sections, target)));
        return out;
    }

    /** The settings sections as apply writes them for the target. */
    private static Map<String, JsonNode> written(Map<String, JsonNode> sections, Target target) {
        if (!target.web()) {
            return Applier.cliSections(sections);
        }
        Map<String, JsonNode> out = new LinkedHashMap<>();
        // agents are only compared by name here: their prompt files are read at apply
        sections.forEach((name, value) -> {
            if (!"agents".equals(name)) {
                out.put(name, value);
            }
        });
        Map<String, JsonNode> web = Applier.webSections(out);
        if (sections.containsKey("agents")) {
            web.put("agents", sections.get("agents"));
        }
        if (sections.containsKey(ImageSettings.SECTION)) {
            web.put(ImageSettings.SECTION, sections.get(ImageSettings.SECTION));
        }
        return web;
    }

    /** Global skills: the draft's are added to the skill store, or replace the one of the same name. */
    private static ObjectNode skills(Path current, JsonNode draft) {
        ArrayNode added = MAPPER.createArrayNode();
        ArrayNode changed = MAPPER.createArrayNode();
        for (JsonNode skill : draft == null || !draft.isArray() ? MAPPER.createArrayNode() : draft) {
            String name = skill.path("name").asText();
            (Files.isRegularFile(current.resolve(name + ".md")) ? changed : added).add(name);
        }
        ObjectNode out = MAPPER.createObjectNode();
        out.set("added", added);
        out.set("changed", changed);
        out.set("removed", MAPPER.createArrayNode());
        return out;
    }

    private static List<String> notes(Map<String, JsonNode> sections, Target target) {
        List<String> out = new ArrayList<>();
        if (target.web()) {
            List<String> command = IntegrationGroup.commandServerNames(sections.get("mcpServers"));
            if (!command.isEmpty()) {
                out.add("Command-line MCP servers stay in the draft for the command line but are not written for the "
                        + "web interface: " + String.join(", ", command));
            }
            if (sections.get("skills") != null && sections.get("skills").size() > 0) {
                out.add("Global skills are copied from their files into the web skill store; skills already there are kept.");
            }
            if (sections.get("agents") != null && sections.get("agents").toString().contains("promptFile")) {
                out.add("Agent prompt files are read now and written inline: the web interface reads no file of the server.");
            }
        }
        return out;
    }

    public static List<Warning> warnings(DraftService drafts) {
        WizardChoices choices = drafts.choices().orElse(null);
        Target target = Target.of(choices);
        List<User> users = target.web() ? drafts.users().all() : List.of();
        return warnings(choices.level(), choices.authMode(), target.web(), drafts.sections(),
                draftRoles(drafts, target), users);
    }

    private static Map<String, JsonNode> draftRoles(DraftService drafts, Target target) {
        return target.web() ? files(drafts.permissionsDir()) : Map.of();
    }

    static List<Warning> warnings(String level, String authMode, boolean web, Map<String, JsonNode> sections,
                                  Map<String, JsonNode> roles, List<User> users) {
        JsonNode tree = MAPPER.valueToTree(sections);
        List<Warning> out = new ArrayList<>();
        String effective = level == null ? "standard" : level;
        boolean hardened = "hardened".equals(effective);
        if (!hardened) {
            out.add(new Warning("level", "Security level '" + effective
                    + "' is not hardened: these settings are for testing. Confirm to accept them."));
        }
        if (web && sections.containsKey("instructionFiles")) {
            out.add(new Warning("web-paths", "instructionFiles is not written: the web interface reads no file of the "
                    + "server. Add those instructions in the jllm admin pages after the first start."));
        }
        for (String path : literalSecrets(sections)) {
            out.add(new Warning("literal-secret:" + path, path + " holds a secret as plain text, not an ${ENV_VAR} "
                    + "reference: it is written to the settings as it is."));
        }
        if (web && "both".equals(authMode) && !Applier.hasPasswordAdmin(users)) {
            out.add(new Warning("no-admin", "No user has the role admin and a password: only an OIDC sign-in mapped "
                    + "to admin can administer jllm."));
        }
        if ("quick".equals(effective)) {
            return out;
        }
        if (tree.at("/sandbox/docker/allowInsecure").asBoolean(false)) {
            out.add(new Warning("allow-insecure", "sandbox.docker.allowInsecure is on: the Docker daemon may be reached over plain HTTP."));
        }
        if (hardened) {
            String profile = tree.at("/sandbox/docker/profile").asText("standard");
            if (!"hardened".equalsIgnoreCase(profile)) {
                out.add(new Warning("docker-profile", "sandbox.docker.profile is '" + profile + "', weaker than hardened."));
            }
            if (!tree.at("/web/blockLocalHost").asBoolean(true)) {
                out.add(new Warning("block-local-host", "web.blockLocalHost is off: web_fetch can reach local addresses."));
            }
        }
        roles.forEach((name, role) -> {
            if (hardened) {
                String kind = role.at("/sandbox/kind").asText("none");
                if (WEAK_KINDS.contains(kind) && !"none".equals(kind)) {
                    out.add(new Warning("role-kind:" + name, "Role '" + name + "' uses sandbox kind '" + kind
                            + "', weaker than hardened."));
                }
                if ("docker-isolated".equals(kind) && "user".equals(role.at("/sandbox/scope").asText("chat"))) {
                    out.add(new Warning("role-scope:" + name, "Role '" + name + "' shares one container among all "
                            + "chats of a user (scope user): hardened is scope chat."));
                }
                if ("off".equals(role.path("approval").asText())) {
                    out.add(new Warning("role-approval:" + name, "Role '" + name + "' has approval off: hardened never turns approvals off."));
                }
            }
            if (role.at("/sandbox/cleanup").isObject()) {
                out.add(new Warning("role-cleanup:" + name, "Role '" + name + "' overrides sandbox cleanup. "
                        + "The wizard sets cleanup globally, so this override is not from the wizard."));
            }
        });
        return out;
    }

    private static List<String> literalSecrets(Map<String, JsonNode> sections) {
        List<String> out = new ArrayList<>();
        for (String section : List.of("providers", "mcpServers", "restApis")) {
            JsonNode list = sections.get(section);
            if (list == null || !list.isArray()) {
                continue;
            }
            for (JsonNode entry : list) {
                out.addAll(Secrets.literals(entry, section + "." + entry.path("name").asText("?")));
            }
        }
        return out;
    }

    static Map<String, JsonNode> currentSections(Path file) {
        if (!Files.isRegularFile(file)) {
            return Map.of();
        }
        return new FileSettingsSink(file).sections();
    }

    /** One JSON file per name ({@code <name>.json}), sorted by name. A missing folder reads as empty. */
    static Map<String, JsonNode> files(Path dir) {
        Map<String, JsonNode> out = new TreeMap<>();
        if (!Files.isDirectory(dir)) {
            return out;
        }
        try (Stream<Path> list = Files.list(dir)) {
            list.filter(p -> p.getFileName().toString().endsWith(".json")).sorted().forEach(p -> {
                String name = p.getFileName().toString();
                out.put(name.substring(0, name.length() - ".json".length()), read(p));
            });
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot list " + dir, e);
        }
        return out;
    }

    private static JsonNode read(Path file) {
        try {
            return MAPPER.readTree(file.toFile());
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + file, e);
        }
    }

    static ObjectNode diff(Map<String, JsonNode> before, Map<String, JsonNode> after) {
        ArrayNode added = MAPPER.createArrayNode();
        ArrayNode changed = MAPPER.createArrayNode();
        ArrayNode removed = MAPPER.createArrayNode();
        after.forEach((name, value) -> {
            if (!before.containsKey(name)) {
                added.add(name);
            } else if (!before.get(name).equals(value)) {
                changed.add(name);
            }
        });
        before.keySet().stream().filter(name -> !after.containsKey(name)).forEach(removed::add);
        ObjectNode out = MAPPER.createObjectNode();
        out.set("added", added);
        out.set("changed", changed);
        out.set("removed", removed);
        return out;
    }
}
