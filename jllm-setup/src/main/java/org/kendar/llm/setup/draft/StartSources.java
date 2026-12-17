package org.kendar.llm.setup.draft;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.kendar.llm.harness.identity.Role;
import org.kendar.llm.harness.identity.RoleRepository;
import org.kendar.llm.harness.identity.User;
import org.kendar.llm.harness.settings.AbstractSettingsSink;
import org.kendar.llm.harness.settings.SettingsLayer;
import org.kendar.llm.web.sql.SqlSettingsSource;
import org.kendar.llm.setup.SetupException;
import org.kendar.llm.web.sql.Database;
import org.kendar.llm.web.sql.Dialect;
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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class StartSources {

    public record Loaded(String origin, Map<String, JsonNode> sections, List<Role> roles, List<User> users) {

        public Loaded(String origin, Map<String, JsonNode> sections) {
            this(origin, sections, List.of(), List.of());
        }
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<LinkedHashMap<String, JsonNode>> SECTIONS = new TypeReference<>() {
    };
    private static final String SQLITE_PREFIX = "jdbc:sqlite:";
    private static final String CLI_SETTINGS = "settings.json";
    private static final String WEB_SETTINGS = "stored-settings.json";
    private static final String WEB_BASE = "config/settings.json";

    private StartSources() {
    }

    public static List<Path> jllmDirectories(Path workdir, Path home) {
        return List.of(workdir.resolve(".jllm"), home.resolve(".jllm"));
    }

    /**
     * Whether a folder holds jllm settings in any layout: a CLI {@code .jllm} folder ({@code settings.json}), a folder
     * holding a web file store ({@code webauth/}), or a web file store itself (the folder {@code jllm.webauth-dir}
     * names, {@code ./webauth} by default).
     */
    public static boolean hasSettings(Path dir) {
        return Files.isRegularFile(dir.resolve(CLI_SETTINGS)) || webauth(dir) != null;
    }

    /** The web file store of {@code dir}: {@code dir} itself, or its {@code webauth} child; null when there is none. */
    static Path webauth(Path dir) {
        if (isWebauth(dir)) {
            return dir;
        }
        Path child = dir.resolve("webauth");
        return isWebauth(child) ? child : null;
    }

    private static boolean isWebauth(Path dir) {
        return Files.isRegularFile(dir.resolve(WEB_SETTINGS)) || Files.isRegularFile(dir.resolve(WEB_BASE))
                || Files.isDirectory(dir.resolve("permissions")) || Files.isDirectory(dir.resolve("users"));
    }

    /**
     * Reads the sections of a jllm folder, layered as jllm does: the CLI {@code settings.json} of a {@code .jllm} folder
     * first, then the web file store's base document ({@code config/settings.json}) and its stored settings
     * ({@code stored-settings.json}). Roles and users come from the web file store.
     */
    public static Loaded fromDirectory(Path dir) {
        if (!hasSettings(dir)) {
            throw SetupException.badRequest("No jllm settings in " + dir + ": expected settings.json (command line), "
                    + "a webauth folder, or a web file store (stored-settings.json, permissions/, users/)");
        }
        Path webauth = webauth(dir);
        Map<String, JsonNode> sections = new LinkedHashMap<>();
        if (!dir.equals(webauth)) {
            sections.putAll(readSections(dir.resolve(CLI_SETTINGS)));
        }
        if (webauth != null) {
            sections.putAll(readSections(webauth.resolve(WEB_BASE)));
            sections.putAll(readSections(webauth.resolve(WEB_SETTINGS)));
        }
        sections.keySet().forEach(StartSources::checkSection);
        if (webauth == null) {
            return new Loaded("directory:" + dir.toAbsolutePath().normalize(), sections);
        }
        RoleRepository roles = new FileRoleRepository(webauth.resolve("permissions"), MAPPER);
        List<Role> roleList = roles.all();
        List<User> users = new FileUserRepository(webauth.resolve("users"), MAPPER, roles).all();
        return new Loaded("directory:" + dir.toAbsolutePath().normalize(), sections, roleList, checkedUsers(roleList, users));
    }

    private static Map<String, JsonNode> readSections(Path file) {
        if (!Files.isRegularFile(file)) {
            return Map.of();
        }
        try {
            return MAPPER.readValue(file.toFile(), SECTIONS);
        } catch (JsonProcessingException e) {
            throw SetupException.badRequest(file + " is not valid JSON: " + e.getOriginalMessage());
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + file, e);
        }
    }

    public static Loaded fromSql(String jdbcUrl, String user, String password) {
        SqlConfig config;
        try {
            config = new SqlConfig(jdbcUrl, user, password, 1, null);
        } catch (IllegalArgumentException e) {
            throw SetupException.badRequest(e.getMessage());
        }
        if (config.dialect() == Dialect.SQLITE && !Files.isRegularFile(sqlitePath(jdbcUrl))) {
            throw SetupException.badRequest("No SQLite file at " + sqlitePath(jdbcUrl));
        }
        Database db;
        try {
            db = Database.open(config);
        } catch (RuntimeException e) {
            throw SetupException.badRequest("Cannot open the SQL store: " + e.getMessage());
        }
        try {
            // the base settings document first, the stored (admin) settings over it, as jllm layers them
            Map<String, JsonNode> sections = new LinkedHashMap<>();
            for (SettingsLayer layer : new SqlSettingsSource(db).layers()) {
                if (layer.tree() != null && layer.tree().isObject()) {
                    layer.tree().fields().forEachRemaining(entry -> sections.put(entry.getKey(), entry.getValue()));
                }
            }
            sections.putAll(new SqlSettingsSink(db).sections());
            sections.keySet().forEach(StartSources::checkSection);
            List<Role> roles = new SqlRoleRepository(db).all();
            List<User> users = new SqlUserRepository(db).all();
            return new Loaded("sql:" + config.dialect().name().toLowerCase(), sections, roles, checkedUsers(roles, users));
        } finally {
            db.close();
        }
    }

    private static List<User> checkedUsers(List<Role> roles, List<User> users) {
        Set<String> names = new HashSet<>(roles.stream().map(Role::name).toList());
        names.add(User.ADMIN_ROLE);
        users.stream()
                .filter(user -> !names.contains(user.role()))
                .findFirst()
                .ifPresent(user -> {
                    throw SetupException.badRequest("User " + user.id() + " has the role " + user.role()
                            + ", which is not in the source");
                });
        return users;
    }

    private static Path sqlitePath(String jdbcUrl) {
        String file = jdbcUrl.substring(SQLITE_PREFIX.length());
        int query = file.indexOf('?');
        return Path.of(query >= 0 ? file.substring(0, query) : file).toAbsolutePath().normalize();
    }

    static void checkSection(String name) {
        try {
            AbstractSettingsSink.checkSection(name);
        } catch (IllegalArgumentException e) {
            throw SetupException.badRequest(e.getMessage());
        }
    }
}
