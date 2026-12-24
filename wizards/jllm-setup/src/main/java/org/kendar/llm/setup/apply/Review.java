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
import org.kendar.llm.setup.group.PluginFolder;
import org.kendar.llm.setup.group.Secrets;
import org.kendar.llm.web.commons.admin.ImageSettings;
import org.kendar.llm.web.commons.auth.PasswordHasher;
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
        List<String> notes = notes(sections, target);
        if (target.web() && drafts.publicUrl() == null) {
            List<String> redirecting = PluginFolder.of(drafts).needingPublicUrl(sections.get("plugins"));
            if (!redirecting.isEmpty()) {
                notes.add("Apply is refused until group 2 (Plugins) has the public URL of jllm: plugins "
                        + String.join(", ", redirecting) + " log every user in through a browser redirect.");
            }
        }
        out.set("notes", MAPPER.valueToTree(notes));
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
        List<Warning> out = warnings(choices.level(), choices.authMode(), target.web(), drafts.sections(),
                draftRoles(drafts, target), users);
        pluginWarnings(PluginFolder.of(drafts), drafts.sections().get("plugins"), target.web(), out);
        return out;
    }

    private static void pluginWarnings(PluginFolder folder, JsonNode plugins, boolean web, List<Warning> out) {
        for (String id : PluginFolder.enabled(plugins)) {
            String problem = folder.problem(id, PluginFolder.settings(plugins.get(id)));
            if (problem != null) {
                out.add(new Warning("plugin-settings:" + id, problem + ". The value is written as it is."));
            }
        }
        List<String> tokens = web ? folder.needingTokenKey(plugins) : List.of();
        if (!tokens.isEmpty()) {
            out.add(new Warning("plugin-token-key", "Plugins " + String.join(", ", tokens) + " keep a token for each "
                    + "user: " + RunCommand.TOKEN_KEY_NOTE));
        }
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
            dockerWarnings(tree.at("/sandbox/docker"), out);
        }
        roles.forEach((name, role) -> {
            if (hardened) {
                String kind = role.at("/sandbox/kind").asText("none");
                if (WEAK_KINDS.contains(kind) && !"none".equals(kind)) {
                    out.add(new Warning("role-kind:" + name, "Role '" + name + "' uses sandbox kind '" + kind
                            + "', weaker than hardened."));
                }
                if ("docker-isolated".equals(kind) && ("user".equals(role.at("/sandbox/scope").asText("chat"))
                        || contains(role.at("/sandbox/scopes"), "user"))) {
                    out.add(new Warning("role-scope:" + name, "Role '" + name + "' can share one container among all "
                            + "chats of a user (scope user): hardened is scope chat."));
                }
                if ("docker-isolated".equals(kind) && "default".equals(role.at("/sandbox/network").asText())) {
                    out.add(new Warning("role-network:" + name, "Role '" + name + "' gives its containers a network: "
                            + "hardened is network none."));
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
        if (web && hardened) {
            for (User user : users) {
                if (knownPassword(user)) {
                    out.add(new Warning("known-password:" + user.id(), "User " + user.id() + " still has a demo or "
                            + "default password (the user id, or the id followed by 123): change it in group 6."));
                }
            }
        }
        return out;
    }

    /**
     * {@code sandbox.docker} values set weaker than the hardened configuration guide. An unset value keeps jllm's
     * default, which is the hardened one for each of these (the cpu and memory limits of the guide, network none, scope
     * chat, user 1000:1000), except the process limit, which the hardened level fills in.
     */
    private static void dockerWarnings(JsonNode docker, List<Warning> out) {
        String scope = docker.path("scope").asText("");
        if (!scope.isBlank() && !"chat".equalsIgnoreCase(scope)) {
            out.add(new Warning("docker-scope", "sandbox.docker.scope is '" + scope + "': hardened is chat."));
        }
        String network = docker.path("network").asText("");
        if (!network.isBlank() && !"none".equalsIgnoreCase(network)) {
            out.add(new Warning("docker-network", "sandbox.docker.network is '" + network + "': hardened is none."));
        }
        String user = docker.path("user").asText("").strip();
        if (!user.isBlank() && ("root".equals(user) || "0".equals(user) || user.startsWith("root:") || user.startsWith("0:"))) {
            out.add(new Warning("docker-user", "sandbox.docker.user is '" + user + "': the containers run as root. "
                    + "Hardened is 1000:1000."));
        }
        JsonNode pids = docker.get("pidsLimit");
        if (pids != null && !pids.isNull() && (!pids.canConvertToInt() || pids.asInt() < 1 || pids.asInt() > 128)) {
            out.add(new Warning("docker-pids", "sandbox.docker.pidsLimit is " + pids + ": hardened is 128."));
        }
        String memory = docker.path("memory").asText("");
        if (!memory.isBlank() && !(bytes(memory) > 0 && bytes(memory) <= bytes("512m"))) {
            out.add(new Warning("docker-memory", "sandbox.docker.memory is '" + memory + "': hardened is 512m."));
        }
        String cpus = docker.path("cpus").asText("");
        if (!cpus.isBlank() && !(number(cpus) > 0 && number(cpus) <= 1.0)) {
            out.add(new Warning("docker-cpus", "sandbox.docker.cpus is '" + cpus + "': hardened is 1.0."));
        }
    }

    /** A Docker size ({@code 512m}, {@code 1g}, {@code 1048576}) in bytes; -1 when it is not one. */
    static long bytes(String size) {
        String s = size.strip().toLowerCase(java.util.Locale.ROOT);
        if (s.endsWith("b")) {
            s = s.substring(0, s.length() - 1);
        }
        long unit = 1;
        if (!s.isEmpty() && "kmg".indexOf(s.charAt(s.length() - 1)) >= 0) {
            unit = 1L << (10 * ("kmg".indexOf(s.charAt(s.length() - 1)) + 1));
            s = s.substring(0, s.length() - 1);
        }
        try {
            return Math.round(Double.parseDouble(s) * unit);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static double number(String text) {
        try {
            return Double.parseDouble(text.strip());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static boolean contains(JsonNode list, String value) {
        if (list != null && list.isArray()) {
            for (JsonNode item : list) {
                if (value.equals(item.asText())) {
                    return true;
                }
            }
        }
        return false;
    }

    /** A password sign-in user whose password is the default one (the id) or a demo one of the presets (id + 123). */
    static boolean knownPassword(User user) {
        if (user.password() == null || user.externalId() != null) {
            return false;
        }
        return PasswordHasher.verify(user.id(), PasswordHasher.defaultPassword(user.id()), user.password())
                || PasswordHasher.verify(user.id(), user.id() + "123", user.password());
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
        // the other sections are objects of settings: a secret there too (sandbox.docker.trustStorePassword)
        sections.forEach((section, value) -> {
            if (!List.of("providers", "mcpServers", "restApis").contains(section)) {
                out.addAll(Secrets.literals(value, section));
            }
        });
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
