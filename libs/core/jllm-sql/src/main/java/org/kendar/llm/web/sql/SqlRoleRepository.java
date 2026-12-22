package org.kendar.llm.web.sql;

import org.kendar.llm.harness.identity.Role;
import org.kendar.llm.harness.identity.RoleInUseException;
import org.kendar.llm.harness.identity.User;
import org.kendar.llm.harness.identity.RoleRepository;
import org.kendar.llm.harness.permission.ToolPermission;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/** {@link RoleRepository} on {@code roles}, {@code role_tools} and {@code role_permissions}. */
public final class SqlRoleRepository implements RoleRepository {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(SqlRoleRepository.class);
    private static final Pattern NAME = Pattern.compile("[a-z0-9_-]{1,64}");

    private final Database db;

    public SqlRoleRepository(Database db) {
        this.db = db;
    }

    @Override
    public Optional<Role> find(String name) {
        if (!valid(name)) return Optional.empty();
        return db.tx(tx -> load(tx, name));
    }

    @Override
    public List<Role> all() {
        return db.tx(tx -> {
            List<Role> out = new ArrayList<>();
            for (String n : tx.query("SELECT name FROM roles ORDER BY name", rs -> rs.getString(1))) {
                load(tx, n).ifPresent(out::add);
            }
            return out;
        });
    }

    @Override
    public void save(Role role) {
        if (!valid(role.name())) throw new IllegalArgumentException("Invalid role name: " + role.name());
        db.run(tx -> {
            tx.upsert("roles", List.of("name"), List.of("read_only", "approval", "unattended", "settings"),
                    role.name(), role.readOnly(), role.approval(), role.unattended(), settingsJson(role));
            tx.update("DELETE FROM role_tools WHERE role = ?", role.name());
            tx.update("DELETE FROM role_permissions WHERE role = ?", role.name());
            int ord = 0;
            for (String t : role.tools()) {
                tx.update("INSERT INTO role_tools (role, ord, pattern) VALUES (?, ?, ?)", role.name(), ord++, t);
            }
            ord = 0;
            for (var e : role.toolPermissions().entrySet()) {
                tx.update("INSERT INTO role_permissions (role, ord, pattern, permission) VALUES (?, ?, ?, ?)",
                        role.name(), ord++, e.getKey(), e.getValue().name().toLowerCase(java.util.Locale.ROOT));
            }
        });
    }

    @Override
    public boolean delete(String name) {
        if (User.ADMIN_ROLE.equals(name)) throw new IllegalArgumentException("The admin role cannot be deleted");
        if (!valid(name)) return false;
        return db.tx(tx -> {
            List<String> holders = tx.query("SELECT id FROM users WHERE role = ? ORDER BY id", rs -> rs.getString(1), name);
            if (!holders.isEmpty()) throw new RoleInUseException(name, holders);
            tx.update("DELETE FROM role_tools WHERE role = ?", name);
            tx.update("DELETE FROM role_permissions WHERE role = ?", name);
            return tx.update("DELETE FROM roles WHERE name = ?", name) > 0;
        });
    }

    /** {@code roles.settings}: the settings map as one JSON object; null when empty. */
    private static String settingsJson(Role role) {
        if (role.settings().isEmpty()) return null;
        ObjectNode root = MAPPER.createObjectNode();
        role.settings().forEach(root::set);
        return root.toString();
    }

    /** A missing or unreadable value is no settings: a bad row must not stop the server (logged). */
    private static Map<String, JsonNode> settingsOf(String role, String json) {
        Map<String, JsonNode> out = new LinkedHashMap<>();
        if (json == null || json.isBlank()) return out;
        try {
            JsonNode n = MAPPER.readTree(json);
            if (n != null && n.isObject()) n.fields().forEachRemaining(e -> out.put(e.getKey(), e.getValue()));
            else log.warn("Settings of role {} ignored: not a JSON object", role);
        } catch (IOException e) {
            log.warn("Settings of role {} ignored: {}", role, e.getMessage());
        }
        return out;
    }

    private static boolean valid(String name) {
        return name != null && NAME.matcher(name).matches();
    }

    private static Optional<Role> load(Tx tx, String name) {
        return tx.one("SELECT read_only, approval, unattended, settings FROM roles WHERE name = ?",
                rs -> new Object[]{rs.getInt(1) != 0, rs.getString(2), rs.getInt(3) != 0, rs.getString(4)}, name).map(r -> {
            List<String> tools = tx.query("SELECT pattern FROM role_tools WHERE role = ? ORDER BY ord",
                    rs -> rs.getString(1), name);
            Map<String, ToolPermission> perms = new LinkedHashMap<>();
            tx.query("SELECT pattern, permission FROM role_permissions WHERE role = ? ORDER BY ord",
                    rs -> new String[]{rs.getString(1), rs.getString(2)}, name)
                    .forEach(p -> perms.put(p[0], ToolPermission.parse(p[1])));
            Map<String, JsonNode> settings = settingsOf(name, (String) r[3]);
            // a key the role owns (the old unattended setting): the stored role is of an older format, not a setting
            settings.keySet().stream().filter(k -> !Role.settingKey(k)).findFirst().ifPresent(k -> {
                throw new IllegalStateException("Stored role " + name + " has the setting '" + k
                        + "', which is not a setting any more: save the role again");
            });
            try {
                return new Role(name, tools, (Boolean) r[0], (String) r[1], (Boolean) r[2], perms, settings);
            } catch (IllegalArgumentException e) { // stored settings over the caps: keep the role, drop them
                if (settings.isEmpty()) throw e;
                log.warn("Settings of role {} ignored: {}", name, e.getMessage());
                return new Role(name, tools, (Boolean) r[0], (String) r[1], (Boolean) r[2], perms, Map.of());
            }
        });
    }
}
