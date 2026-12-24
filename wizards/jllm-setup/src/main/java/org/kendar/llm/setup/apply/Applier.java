package org.kendar.llm.setup.apply;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.identity.Role;
import org.kendar.llm.harness.identity.RoleRepository;
import org.kendar.llm.harness.identity.SkillRepository;
import org.kendar.llm.harness.identity.User;
import org.kendar.llm.harness.settings.FileSettingsSink;
import org.kendar.llm.harness.settings.HarnessSettingsLoader;
import org.kendar.llm.harness.settings.PathSettings;
import org.kendar.llm.harness.settings.SettingsSink;
import org.kendar.llm.setup.SetupException;
import org.kendar.llm.setup.draft.DraftService;
import org.kendar.llm.setup.draft.WizardChoices;
import org.kendar.llm.setup.group.IntegrationGroup;
import org.kendar.llm.setup.group.PluginFolder;
import org.kendar.llm.web.commons.admin.ImageSettings;
import org.kendar.llm.web.sql.Database;
import org.kendar.llm.web.sql.SqlConfig;
import org.kendar.llm.web.sql.SqlRoleRepository;
import org.kendar.llm.web.sql.SqlSettingsSink;
import org.kendar.llm.web.sql.SqlSkillRepository;
import org.kendar.llm.web.sql.SqlUserRepository;
import org.kendar.llm.web.users.FileRoleRepository;
import org.kendar.llm.web.users.FileSkillRepository;
import org.kendar.llm.web.users.FileUserRepository;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Group 7 apply. The draft is copied into a staging tree in the web file-store layout, validated by loading it through
 * jllm's own readers, and only then replaces the target: the live files (moved to {@code backups/} first), or the SQL
 * store (exported to {@code backups/} first, and restored from that export when the write fails). Both targets end up
 * holding exactly the draft's settings, roles and users; global skills are added to the ones the target has.
 */
public final class Applier {

    public record Request(List<String> confirmed, String jdbcUrl, String user, String password) {
    }

    static final String SKILLS = "global-skills";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS").withZone(ZoneOffset.UTC);
    /** {@code password=}, and MySQL's {@code password1=} to {@code password3=} (multi-factor). */
    private static final Pattern PASSWORD_PARAM = Pattern.compile("(?i)([?&;])password\\d?=[^&;]*");
    /** MySQL key-value host: {@code address=(host=h)(password=x)}. */
    private static final Pattern PASSWORD_PROPERTY = Pattern.compile("(?i)\\(password\\d?=[^)]*\\)");
    /** MySQL user info: {@code jdbc:mysql://user:password@host}. */
    private static final Pattern USER_INFO_PASSWORD = Pattern.compile("(//|,)([^/:@,?;]*):[^/,?;]*@");

    private final DraftService drafts;

    public Applier(DraftService drafts) {
        this.drafts = drafts;
    }

    public ObjectNode apply(Request request) {
        WizardChoices choices = drafts.choices().orElse(null);
        Target target = Target.of(choices);
        Set<String> confirmed = new HashSet<>(request.confirmed() == null ? List.of() : request.confirmed());
        List<String> pending = Review.warnings(drafts).stream()
                .map(Review.Warning::id)
                .filter(id -> !confirmed.contains(id))
                .toList();
        if (!pending.isEmpty()) {
            throw SetupException.conflict("confirmation_required",
                    "Confirm the weaker settings before apply: " + String.join(", ", pending));
        }
        if (target.sql()) {
            return applySql(request, choices, target);
        }
        Path created = firstMissing(target.root());
        createDirectories(target.root());
        Path stage = createStage(target.root());
        boolean done = false;
        try {
            stage(stage, target, choices);
            validate(stage, target, choices);
            Path backup = swap(stage, target);
            drafts.markApplied(null);
            done = true;
            return result(target, backup);
        } finally {
            deleteTree(stage);
            if (!done && created != null) {
                deleteTree(created);
            }
        }
    }

    /**
     * The draft written and checked as apply writes it for {@code target}, in a new folder under the draft root that the
     * caller deletes ({@link #deleteTree}).
     */
    Path stageChecked(Target target, WizardChoices choices) {
        Path stage = createStage(drafts.root());
        try {
            stage(stage, target, choices);
            validate(stage, target, choices);
            return stage;
        } catch (RuntimeException e) {
            deleteTree(stage);
            throw e;
        }
    }

    private ObjectNode applySql(Request request, WizardChoices choices, Target target) {
        Path stage = createStage(drafts.root());
        try {
            stage(stage, target, choices);
            validate(stage, target, choices);
            Path backup;
            try (Database db = open(request)) {
                backup = drafts.root().resolve("backups").resolve("sql-" + STAMP.format(Instant.now()));
                exportSql(db, backup);
                try {
                    replaceSql(db, stage, false);
                } catch (RuntimeException e) {
                    try {
                        replaceSql(db, backup, true);
                    } catch (RuntimeException restore) {
                        e.addSuppressed(restore);
                        throw SetupException.conflict("apply_failed", "The SQL write failed and the restore failed too: "
                                + e.getMessage() + ". The previous content is exported in " + backup);
                    }
                    throw SetupException.conflict("apply_failed", "The SQL write failed and the previous content was "
                            + "restored: " + e.getMessage());
                }
            }
            drafts.markApplied(withoutPassword(request.jdbcUrl()));
            return result(target, backup);
        } finally {
            deleteTree(stage);
        }
    }

    /** The JDBC URL without any {@code password=} parameter, safe to keep in the wizard files. */
    static String withoutPassword(String jdbcUrl) {
        if (jdbcUrl == null) {
            return null;
        }
        String out = PASSWORD_PARAM.matcher(jdbcUrl).replaceAll("$1");
        out = PASSWORD_PROPERTY.matcher(out).replaceAll("");
        out = USER_INFO_PASSWORD.matcher(out).replaceAll("$1$2@");
        return out.replace("?&", "?").replace("&&", "&").replaceAll("[?&;]$", "");
    }

    static Database open(Request request) {
        SqlConfig config;
        try {
            config = new SqlConfig(request.jdbcUrl(), request.user(), request.password(), 1, null);
        } catch (IllegalArgumentException e) {
            throw SetupException.badRequest(e.getMessage());
        }
        try {
            return Database.open(config);
        } catch (RuntimeException e) {
            throw SetupException.badRequest("Cannot open the SQL store: " + e.getMessage());
        }
    }

    private static Path firstMissing(Path dir) {
        Path missing = null;
        for (Path p = dir.toAbsolutePath(); p != null && !Files.exists(p); p = p.getParent()) {
            missing = p;
        }
        return missing;
    }

    private static Path createStage(Path parent) {
        createDirectories(parent);
        try {
            return Files.createTempDirectory(parent, ".setup-stage-");
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot create a staging folder in " + parent, e);
        }
    }

    private void stage(Path stage, Target target, WizardChoices choices) {
        Path settings = stage.resolve(target.settingsName());
        writeString(settings, "{}");
        FileSettingsSink sink = new FileSettingsSink(settings);
        Map<String, JsonNode> sections = target.web() ? webSections(drafts.sections()) : cliSections(drafts.sections());
        sections.forEach(sink::put);
        if (!target.web()) {
            return;
        }
        copyJson(drafts.permissionsDir(), stage.resolve(Target.PERMISSIONS));
        copyJson(drafts.usersDir(), stage.resolve(Target.USERS));
        List<Role> roles = new FileRoleRepository(stage.resolve(Target.PERMISSIONS), MAPPER).all();
        Map<String, String> inUse = ImageSettings.inUse(roles);
        JsonNode catalog = drafts.sections().get(ImageSettings.SECTION);
        try {
            if (catalog != null) {
                new ImageSettings(sink).put(catalog, inUse);
            } else if (!inUse.isEmpty()) {
                ObjectNode empty = MAPPER.createObjectNode();
                empty.putArray("images");
                new ImageSettings(sink).put(empty, inUse);
            }
        } catch (IllegalArgumentException e) {
            throw SetupException.conflict("validation_failed", e.getMessage());
        }
        if (!target.sql()) {
            copyTree(target.root().resolve(SKILLS), stage.resolve(SKILLS));
        }
        writeSkills(new FileSkillRepository(stage), drafts.sections().get("skills"));
    }

    /** The command line: every section but those of the web host ({@code web.*}, such as the image catalog). */
    static Map<String, JsonNode> cliSections(Map<String, JsonNode> draft) {
        Map<String, JsonNode> out = new LinkedHashMap<>();
        draft.forEach((name, value) -> {
            if (!SettingsSink.hostSection(name)) {
                out.put(name, value);
            }
        });
        return out;
    }

    /**
     * The web host: no command-line MCP server, no global skill as a path (they go to the skill store), agent prompts
     * inline instead of read from a file, and no {@code instructionFiles} (the review step asks to confirm dropping
     * them). The image catalog is written apart, through the admin API's checks.
     */
    static Map<String, JsonNode> webSections(Map<String, JsonNode> draft) {
        Map<String, JsonNode> out = new LinkedHashMap<>();
        draft.forEach((name, value) -> {
            switch (name) {
                case ImageSettings.SECTION, "skills", "instructionFiles" -> {
                }
                case "mcpServers" -> {
                    JsonNode kept = IntegrationGroup.withoutCommandServers(value);
                    if (!kept.isEmpty()) {
                        out.put(name, kept);
                    }
                }
                case "agents" -> out.put(name, inlineAgents(value));
                default -> out.put(name, value);
            }
        });
        return out;
    }

    private static JsonNode inlineAgents(JsonNode agents) {
        if (agents == null || !agents.isArray()) {
            return agents;
        }
        ArrayNode out = MAPPER.createArrayNode();
        for (JsonNode agent : agents) {
            if (!agent.isObject() || !agent.hasNonNull("promptFile")) {
                out.add(agent);
                continue;
            }
            ObjectNode copy = ((ObjectNode) agent).deepCopy();
            String file = copy.remove("promptFile").asText();
            if (copy.path("prompt").asText("").isBlank()) {
                try {
                    copy.put("prompt", Files.readString(Path.of(file), StandardCharsets.UTF_8));
                } catch (IOException | RuntimeException e) {
                    throw SetupException.conflict("validation_failed", "Agent '" + copy.path("name").asText()
                            + "': the web interface needs the prompt inline, and its prompt file " + file
                            + " cannot be read");
                }
            }
            out.add(copy);
        }
        return out;
    }

    /** Each global skill of the draft (a markdown file) as a skill of the web skill store. */
    static void writeSkills(SkillRepository store, JsonNode skills) {
        if (skills == null || !skills.isArray()) {
            return;
        }
        for (JsonNode skill : skills) {
            String name = skill.path("name").asText();
            Path file = Path.of(skill.path("path").asText());
            String text;
            try {
                text = Files.readString(file, StandardCharsets.UTF_8).replace("\r\n", "\n");
            } catch (IOException | RuntimeException e) {
                throw SetupException.conflict("validation_failed", "Skill '" + name + "': cannot read " + file);
            }
            String description = skill.hasNonNull("description") ? skill.get("description").asText() : null;
            String body = text;
            if (text.startsWith("---\n")) {
                int end = text.indexOf("\n---", 4);
                if (end > 0) {
                    for (String line : text.substring(4, end).split("\n")) {
                        if (description == null && line.startsWith("description:")) {
                            description = line.substring("description:".length()).strip();
                        }
                    }
                    int after = text.indexOf('\n', end + 4);
                    body = after < 0 ? "" : text.substring(after + 1);
                }
            }
            try {
                store.writeGlobal(name, description, body);
            } catch (RuntimeException e) {
                throw SetupException.conflict("validation_failed", "Skill '" + name + "': " + e.getMessage());
            }
        }
    }

    private void validate(Path stage, Target target, WizardChoices choices) {
        Path settings = stage.resolve(target.settingsName());
        try {
            HarnessSettingsLoader.load(settings, name -> "set-at-runtime");
            if (target.web()) {
                PathSettings.check(MAPPER.readTree(settings.toFile()), target.settingsName());
            }
        } catch (IOException | RuntimeException e) {
            throw SetupException.conflict("validation_failed", "The settings do not load: " + e.getMessage());
        }
        if (!target.web()) {
            return;
        }
        if (drafts.publicUrl() == null) {
            List<String> redirecting = PluginFolder.of(drafts).needingPublicUrl(drafts.sections().get("plugins"));
            if (!redirecting.isEmpty()) {
                throw SetupException.conflict("validation_failed", "Plugins " + String.join(", ", redirecting)
                        + " log every user in through a browser redirect, and jllm-web does not start without its public "
                        + "URL: give it in group 2 (Plugins)");
            }
        }
        RoleRepository roles = new FileRoleRepository(stage.resolve(Target.PERMISSIONS), MAPPER);
        requireCount(stage.resolve(Target.PERMISSIONS), roles.all().size(), "role");
        List<User> users = new FileUserRepository(stage.resolve(Target.USERS), MAPPER, roles).all();
        requireCount(stage.resolve(Target.USERS), users.size(), "user");
        checkUsers(users, roles.all(), choices.authMode());
    }

    static void checkUsers(List<User> users, List<Role> roles, String authMode) {
        Set<String> known = new HashSet<>(roles.stream().map(Role::name).toList());
        known.add(User.ADMIN_ROLE);
        for (User user : users) {
            if (!known.contains(user.role())) {
                throw SetupException.conflict("validation_failed",
                        "User " + user.id() + " has the role " + user.role() + ", which is not defined");
            }
            if (user.password() == null && user.externalId() == null) {
                throw SetupException.conflict("validation_failed",
                        "User " + user.id() + " has no password. Set one in group 6 (Users)");
            }
        }
        if ("password".equals(authMode == null ? "password" : authMode) && !hasPasswordAdmin(users)) {
            throw SetupException.conflict("validation_failed",
                    "Nobody could sign in as administrator: add a user with the role admin and a password in group 6 (Users)");
        }
    }

    static boolean hasPasswordAdmin(List<User> users) {
        return users.stream().anyMatch(u -> User.ADMIN_ROLE.equals(u.role()) && u.password() != null);
    }

    private static void requireCount(Path dir, int loaded, String what) {
        long files = countJson(dir);
        if (files != loaded) {
            throw SetupException.conflict("validation_failed", "A " + what + " file in the draft does not load");
        }
    }

    private static long countJson(Path dir) {
        if (!Files.isDirectory(dir)) {
            return 0;
        }
        try (Stream<Path> list = Files.list(dir)) {
            return list.filter(p -> p.getFileName().toString().endsWith(".json")).count();
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot list " + dir, e);
        }
    }

    /** Moves each live child aside into backups/, then moves the staged child into place. Rolls back on failure. */
    private Path swap(Path stage, Target target) {
        Path backup = drafts.root().resolve("backups").resolve("apply-" + STAMP.format(Instant.now()));
        List<String> aside = new ArrayList<>();
        List<String> placed = new ArrayList<>();
        try {
            createDirectories(backup);
            for (String child : target.managed()) {
                Path live = target.root().resolve(child);
                if (Files.exists(live)) {
                    move(live, backup.resolve(child));
                    aside.add(child);
                }
            }
            for (String child : target.managed()) {
                Path staged = stage.resolve(child);
                if (Files.exists(staged)) {
                    move(staged, target.root().resolve(child));
                    placed.add(child);
                }
            }
        } catch (RuntimeException e) {
            rollback(target, backup, aside, placed);
            throw e;
        }
        if (aside.isEmpty()) {
            deleteTree(backup);
            return null;
        }
        return backup;
    }

    private static void rollback(Target target, Path backup, List<String> aside, List<String> placed) {
        for (String child : placed) {
            deleteTree(target.root().resolve(child));
        }
        for (String child : aside) {
            try {
                move(backup.resolve(child), target.root().resolve(child));
            } catch (RuntimeException ignored) {
                // The backup copy stays in backups/ for manual recovery.
            }
        }
    }

    /** The settings, roles, users and global skills of the SQL store, in the web file-store layout. */
    static void exportSql(Database db, Path dir) {
        createDirectories(dir);
        Path settings = dir.resolve(Target.WEB_SETTINGS);
        writeString(settings, "{}");
        FileSettingsSink sink = new FileSettingsSink(settings);
        new SqlSettingsSink(db).sections().forEach(sink::put);
        RoleRepository roles = new FileRoleRepository(dir.resolve(Target.PERMISSIONS), MAPPER);
        List<Role> sqlRoles = new SqlRoleRepository(db).all();
        sqlRoles.stream().filter(role -> !role.fixed()).forEach(roles::save);
        FileUserRepository users = new FileUserRepository(dir.resolve(Target.USERS), MAPPER, roles);
        new SqlUserRepository(db).all().forEach(user -> copyUser(users, user));
        FileSkillRepository skills = new FileSkillRepository(dir);
        new SqlSkillRepository(db).global().forEach(s -> skills.writeGlobal(s.name(), s.description(), s.content()));
    }

    /**
     * Makes the SQL store hold the settings, roles and users of a file-store tree: what the tree lacks is removed.
     * Global skills of the tree are written; with {@code replaceSkills} the other global skills are removed too.
     */
    static void replaceSql(Database db, Path tree, boolean replaceSkills) {
        SqlSettingsSink sink = new SqlSettingsSink(db);
        Path settingsFile = tree.resolve(Target.WEB_SETTINGS);
        Map<String, JsonNode> desired = Files.isRegularFile(settingsFile)
                ? new FileSettingsSink(settingsFile).sections() : Map.of();
        sink.sections().keySet().stream().filter(name -> !desired.containsKey(name)).toList().forEach(sink::remove);
        desired.forEach(sink::put);

        RoleRepository fileRoles = new FileRoleRepository(tree.resolve(Target.PERMISSIONS), MAPPER);
        List<Role> roles = fileRoles.all().stream().filter(role -> !role.fixed()).toList();
        SqlRoleRepository sqlRoles = new SqlRoleRepository(db);
        roles.forEach(sqlRoles::save);

        List<User> users = new FileUserRepository(tree.resolve(Target.USERS), MAPPER, fileRoles).all();
        Set<String> userIds = new HashSet<>(users.stream().map(User::id).toList());
        SqlUserRepository sqlUsers = new SqlUserRepository(db);
        sqlUsers.all().stream().map(User::id).filter(id -> !userIds.contains(id)).toList().forEach(sqlUsers::delete);
        users.forEach(user -> upsert(sqlUsers, user));

        Set<String> roleNames = new HashSet<>(roles.stream().map(Role::name).toList());
        sqlRoles.all().stream()
                .filter(role -> !role.fixed() && !roleNames.contains(role.name()))
                .map(Role::name)
                .toList()
                .forEach(sqlRoles::delete);

        List<SkillRepository.Skill> skills = new FileSkillRepository(tree).global();
        SqlSkillRepository sqlSkills = new SqlSkillRepository(db);
        skills.forEach(s -> sqlSkills.writeGlobal(s.name(), s.description(), s.content()));
        if (replaceSkills) {
            Set<String> skillNames = new HashSet<>(skills.stream().map(SkillRepository.Skill::name).toList());
            sqlSkills.global().stream().map(SkillRepository.Skill::name).filter(n -> !skillNames.contains(n))
                    .toList().forEach(sqlSkills::deleteGlobal);
        }
    }

    private static void copyUser(FileUserRepository target, User user) {
        if (user.externalId() != null) {
            target.createExternal(user.id(), user.name(), user.role(), user.email(), user.externalId());
        } else {
            target.create(user.id(), user.name(), user.role(), user.password(), user.email());
        }
        target.setCredentials(user.id(), user.credentials());
        target.setDisabledTools(user.id(), user.disabledTools());
        target.setDisabledSkills(user.id(), user.disabledSkills());
        if (user.settings() != null) {
            target.setSettings(user.id(), user.settings());
        }
        target.setLimits(user.id(), user.limits());
        target.setFlowTools(user.id(), user.flowTools());
        target.setExpiry(user.id(), user.expiresAt());
    }

    /** The SQL user made equal to {@code user}: every field set, cleared when {@code user} has none. */
    private static void upsert(SqlUserRepository sql, User user) {
        if (sql.exists(user.id())) {
            sql.setName(user.id(), user.name());
            sql.setRole(user.id(), user.role());
        } else if (user.externalId() != null) {
            sql.createExternal(user.id(), user.name(), user.role(), user.email(), user.externalId());
        } else {
            sql.create(user.id(), user.name(), user.role(), user.password(), user.email());
        }
        sql.setEmail(user.id(), user.email());
        sql.setPassword(user.id(), user.password());
        sql.setExternalId(user.id(), user.externalId());
        sql.setExpiry(user.id(), user.expiresAt());
        sql.setLimits(user.id(), user.limits());
        sql.setFlowTools(user.id(), user.flowTools());
        sql.setSettings(user.id(), user.settings());
        sql.setCredentials(user.id(), user.credentials());
        sql.setDisabledTools(user.id(), user.disabledTools());
        sql.setDisabledSkills(user.id(), user.disabledSkills());
    }

    private static ObjectNode result(Target target, Path backup) {
        ObjectNode out = MAPPER.createObjectNode();
        out.put("applied", true);
        out.put("target", target.describe());
        out.put("backup", backup == null ? null : backup.toString());
        return out;
    }

    private static void writeString(Path file, String text) {
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, text);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot write " + file, e);
        }
    }

    private static void createDirectories(Path dir) {
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot create " + dir, e);
        }
    }

    private static void move(Path from, Path to) {
        try {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot move " + from + " to " + to, e);
        }
    }

    private static void copyJson(Path from, Path to) {
        if (!Files.isDirectory(from)) {
            return;
        }
        try (Stream<Path> list = Files.list(from)) {
            Files.createDirectories(to);
            list.filter(p -> p.getFileName().toString().endsWith(".json"))
                    .forEach(p -> copy(p, to.resolve(p.getFileName())));
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot copy " + from, e);
        }
    }

    private static void copyTree(Path from, Path to) {
        if (!Files.isDirectory(from)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(from)) {
            for (Path p : walk.toList()) {
                Path dest = to.resolve(from.relativize(p).toString());
                if (Files.isDirectory(p)) {
                    Files.createDirectories(dest);
                } else {
                    copy(p, dest);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot copy " + from, e);
        }
    }

    private static void copy(Path from, Path to) {
        try {
            Files.copy(from, to, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot copy " + from, e);
        }
    }

    static void deleteTree(Path path) {
        if (!Files.exists(path)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(path)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.delete(p);
                } catch (IOException e) {
                    throw new UncheckedIOException("Cannot delete " + p, e);
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot delete " + path, e);
        }
    }
}
