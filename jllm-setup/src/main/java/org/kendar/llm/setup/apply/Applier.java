package org.kendar.llm.setup.apply;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.identity.Role;
import org.kendar.llm.harness.identity.RoleRepository;
import org.kendar.llm.harness.identity.User;
import org.kendar.llm.harness.settings.FileSettingsSink;
import org.kendar.llm.harness.settings.HarnessSettingsLoader;
import org.kendar.llm.setup.SetupException;
import org.kendar.llm.setup.draft.DraftService;
import org.kendar.llm.setup.draft.WizardChoices;
import org.kendar.llm.web.commons.admin.ImageSettings;
import org.kendar.llm.web.sql.Database;
import org.kendar.llm.web.sql.SqlConfig;
import org.kendar.llm.web.sql.SqlRoleRepository;
import org.kendar.llm.web.sql.SqlSettingsSink;
import org.kendar.llm.web.sql.SqlUserRepository;
import org.kendar.llm.web.users.FileRoleRepository;
import org.kendar.llm.web.users.FileUserRepository;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Group 7 apply. The draft is copied into a staging tree, validated by loading it through jllm's own readers, and
 * only then does it replace the live files. The live files it replaces are copied to {@code backups/} first.
 */
public final class Applier {

    public record Request(List<String> confirmed, String jdbcUrl, String user, String password) {
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS").withZone(ZoneOffset.UTC);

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
        boolean createdRoot = !target.sql() && !Files.exists(target.root());
        Path stage = createStage(target.sql() ? drafts.root() : createTarget(target));
        boolean done = false;
        try {
            stage(stage, target);
            validate(stage, target);
            ObjectNode result;
            if (target.sql()) {
                writeSql(stage, request);
                result = result(target, null);
            } else {
                result = result(target, swap(stage, target));
            }
            done = true;
            return result;
        } finally {
            deleteTree(stage);
            if (!done && createdRoot) {
                deleteTree(target.root());
            }
        }
    }

    private Path createTarget(Target target) {
        try {
            Files.createDirectories(target.root());
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot create " + target.root(), e);
        }
        return target.root();
    }

    private static Path createStage(Path parent) {
        try {
            return Files.createTempDirectory(parent, ".setup-stage-");
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot create a staging folder in " + parent, e);
        }
    }

    private void stage(Path stage, Target target) {
        Path settings = stage.resolve(target.settingsName());
        try {
            if (!Files.exists(settings)) {
                Files.writeString(settings, "{}");
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot create " + settings, e);
        }
        FileSettingsSink sink = new FileSettingsSink(settings);
        drafts.sections().forEach((name, value) -> {
            if (!(target.web() && ImageSettings.SECTION.equals(name))) {
                sink.put(name, value);
            }
        });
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
    }

    private void validate(Path stage, Target target) {
        try {
            HarnessSettingsLoader.load(stage.resolve(target.settingsName()), name -> "set-at-runtime");
        } catch (RuntimeException e) {
            throw SetupException.conflict("validation_failed", "The settings do not load: " + e.getMessage());
        }
        if (!target.web()) {
            return;
        }
        RoleRepository roles = new FileRoleRepository(stage.resolve(Target.PERMISSIONS), MAPPER);
        requireCount(stage.resolve(Target.PERMISSIONS), roles.all().size(), "role");
        List<User> users = new FileUserRepository(stage.resolve(Target.USERS), MAPPER, roles).all();
        requireCount(stage.resolve(Target.USERS), users.size(), "user");
        checkUsers(users, roles.all());
    }

    private static void checkUsers(List<User> users, List<Role> roles) {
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

    private void writeSql(Path stage, Request request) {
        SqlConfig config;
        try {
            config = new SqlConfig(request.jdbcUrl(), request.user(), request.password(), 1, null);
        } catch (IllegalArgumentException e) {
            throw SetupException.badRequest(e.getMessage());
        }
        Database db;
        try {
            db = Database.open(config);
        } catch (RuntimeException e) {
            throw SetupException.badRequest("Cannot open the SQL store: " + e.getMessage());
        }
        try {
            SqlSettingsSink settings = new SqlSettingsSink(db);
            new FileSettingsSink(stage.resolve(Target.WEB_SETTINGS)).sections()
                    .forEach(settings::put);
            RoleRepository roles = new FileRoleRepository(stage.resolve(Target.PERMISSIONS), MAPPER);
            SqlRoleRepository sqlRoles = new SqlRoleRepository(db);
            roles.all().forEach(sqlRoles::save);
            SqlUserRepository sqlUsers = new SqlUserRepository(db);
            new FileUserRepository(stage.resolve(Target.USERS), MAPPER, roles).all()
                    .forEach(user -> upsert(sqlUsers, user));
        } finally {
            db.close();
        }
    }

    private static void upsert(SqlUserRepository sql, User user) {
        if (sql.exists(user.id())) {
            sql.setName(user.id(), user.name());
            sql.setRole(user.id(), user.role());
        } else if (user.externalId() != null) {
            sql.createExternal(user.id(), user.name(), user.role(), user.email(), user.externalId());
        } else {
            sql.create(user.id(), user.name(), user.role(), user.password(), user.email());
        }
        if (user.email() != null) {
            sql.setEmail(user.id(), user.email());
        }
        if (user.password() != null) {
            sql.setPassword(user.id(), user.password());
        }
        if (user.externalId() != null) {
            sql.setExternalId(user.id(), user.externalId());
        }
        if (user.expiresAt() != null) {
            sql.setExpiry(user.id(), user.expiresAt());
        }
        if (user.limits() != null) {
            sql.setLimits(user.id(), user.limits());
        }
        if (user.flowTools() != null) {
            sql.setFlowTools(user.id(), user.flowTools());
        }
        if (user.settings() != null) {
            sql.setSettings(user.id(), user.settings());
        }
        if (user.credentials() != null) {
            sql.setCredentials(user.id(), user.credentials());
        }
        if (user.disabledTools() != null) {
            sql.setDisabledTools(user.id(), user.disabledTools());
        }
        if (user.disabledSkills() != null) {
            sql.setDisabledSkills(user.id(), user.disabledSkills());
        }
    }

    private static ObjectNode result(Target target, Path backup) {
        ObjectNode out = MAPPER.createObjectNode();
        out.put("applied", true);
        out.put("target", target.describe());
        out.put("backup", backup == null ? null : backup.toString());
        return out;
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
