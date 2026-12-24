package org.kendar.llm.web.commons.plugins;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.cluster.Cluster;
import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.identity.Principal;
import org.kendar.llm.harness.identity.Role;
import org.kendar.llm.harness.plugin.PluginCatalog;
import org.kendar.llm.harness.plugin.PluginMerge;
import org.kendar.llm.harness.plugin.PluginServices;
import org.kendar.llm.harness.plugin.PluginValues.Layer;
import org.kendar.llm.harness.plugin.SettingField;
import org.kendar.llm.harness.plugin.SettingField.Level;
import org.kendar.llm.harness.plugin.UserConnection;
import org.kendar.llm.harness.settings.SettingsSink;
import org.kendar.llm.harness.settings.VirtualConfigProvider;
import org.kendar.llm.harness.util.Wildcard;
import org.kendar.llm.web.commons.ApiException;
import org.kendar.llm.web.commons.LoginRequirements;
import org.kendar.llm.web.commons.admin.AdminAudit;
import org.kendar.llm.web.commons.admin.SettingsLease;
import org.kendar.llm.web.commons.users.Permissions;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The settings of the plugins: the global values, the switch, the locks and the role values for the administrators
 * ({@code /api/admin/plugins}, {@code /api/admin/roles/{role}/plugins}), and the users' own values
 * ({@code /api/me/plugins}). The plugins declare the fields; a value is refused when the field does not declare the
 * level, when it does not fit the field, or when the plugin refuses the merged values. Nothing is stored on a refusal.
 * <p>
 * A stored value applies from the next call on every node ({@link StoredPluginValues}); a field that needs a restart
 * applies at the next start. A loaded plugin is switched off and on again at once; one that is not loaded, and one the
 * application passes itself, needs a restart.
 */
public class PluginSettingsApi {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    /** The cluster lease of a change by an administrator. */
    static final String LEASE = "settings:plugins";
    private static final String WHAT = "The plugin settings";
    private static final String ENV = "env:";

    private final VirtualConfigProvider config;
    private final AgentHarness harness;
    private final Permissions permissions;
    private final LoginRequirements logins;
    private final SettingsLease leases;
    private final PluginCatalog catalog;
    private final StoredPluginValues values;

    /**
     * @param config      lists the environment variables a secret may name ({@link VirtualConfigProvider#envAllow})
     * @param sink        where the global and role values go
     * @param permissions the roles; a deleted one takes its values with it
     * @param cluster     serializes the changes of every node
     * @param logins      what the connections of a plugin need from this server
     */
    public PluginSettingsApi(VirtualConfigProvider config, SettingsSink sink, AgentHarness harness,
                             Permissions permissions, Cluster cluster, LoginRequirements logins) {
        this.config = config;
        this.harness = harness;
        this.permissions = permissions;
        this.logins = logins;
        this.leases = new SettingsLease(cluster, sink);
        this.catalog = PluginCatalog.of(harness.services());
        this.values = harness.services().lookup(StoredPluginValues.class)
                .orElseThrow(() -> new IllegalStateException("The harness published no plugin values"));
        permissions.onDelete(this::forgetRole);
    }

    // ---- global

    /** {@code GET /api/admin/plugins}: every plugin found, loaded or not. */
    public Map<String, Object> list() {
        return Map.of("plugins", catalog.all().stream().map(this::adminView).toList());
    }

    /**
     * {@code PUT /api/admin/plugins/{id}}: {@code enabled}, {@code settings} (null resets a key) and {@code locked}
     * (key to true or false). Only what the body names changes.
     *
     * @return the plugin; {@code restartRequired} is true only when this change needs it
     */
    public Map<String, Object> put(String id, Map<String, Object> body) {
        PluginCatalog.Entry plugin = known(id);
        ObjectNode in = body(body, Set.of("enabled", "settings", "locked"));
        JsonNode enable = in.get("enabled");
        if (enable != null && !enable.isBoolean()) throw new ApiException(400, "enabled must be true or false");
        return leases.write(LEASE, WHAT, () -> {
            ObjectNode stored = values.stored(id);
            ObjectNode before = values.global(id);
            boolean wasEnabled = values.enabled(plugin);
            boolean enabled = enable == null ? wasEnabled : enable.asBoolean();
            Change change = change(plugin, Level.GLOBAL, stored.path("settings"), in.get("settings"));
            Set<String> locked = locks(plugin, in.get("locked"));
            ObjectNode after = values.global(id, change.next());
            if (change.any() || enabled && !wasEnabled) validate(plugin, PluginMerge.merge(plugin.descriptor(), after, List.of()));
            if (enabled) refuseUnusableLogins(plugin, wasEnabled ? before : null, after);

            Set<String> wasLocked = values.locked(id);
            if (!locked.equals(wasLocked)) {
                ObjectNode host = values.section(StoredPluginValues.HOST_SECTION);
                ObjectNode locks = child(host, "locks");
                if (locked.isEmpty()) locks.remove(id);
                else locks.set(id, MAPPER.valueToTree(locked));
                if (locks.isEmpty()) host.remove("locks");
                values.store(StoredPluginValues.HOST_SECTION, host);
            }
            if (change.any() || enable != null) {
                if (enable != null) {
                    if (enabled == values.enabledInFiles(plugin)) stored.remove("enabled");
                    else stored.put("enabled", enabled);
                }
                if (change.next().isEmpty()) stored.remove("settings");
                else stored.set("settings", change.next());
                ObjectNode all = values.section(StoredPluginValues.SECTION);
                if (stored.isEmpty()) all.remove(id);
                else all.set(id, stored);
                values.store(StoredPluginValues.SECTION, all);
            }
            List<String> done = new ArrayList<>();
            if (enabled != wasEnabled) done.add(enabled ? "enabled" : "disabled");
            done.addAll(change.done());
            if (!locked.equals(wasLocked)) done.add("locked: " + locked);
            if (!done.isEmpty()) audit("plugin.settings", id, String.join("; ", done));

            Map<String, Object> out = adminView(plugin);
            boolean touched = enabled != wasEnabled || restartFieldsDiffer(plugin, before, after);
            out.put("restartRequired", touched && restartRequired(plugin));
            return out;
        });
    }

    private void refuseUnusableLogins(PluginCatalog.Entry plugin, ObjectNode before, ObjectNode after) {
        var problem = logins.problem(plugin.id(), plugin.descriptor(), after);
        if (problem.isEmpty()) return;
        // a problem that was already there does not block the other settings
        if (before != null && logins.problem(plugin.id(), plugin.descriptor(), before).isPresent()) return;
        throw new ApiException(400, problem.get());
    }

    private Map<String, Object> adminView(PluginCatalog.Entry plugin) {
        String id = plugin.id();
        ObjectNode global = values.global(id);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("description", plugin.descriptor().description());
        m.put("source", plugin.source() == null ? "classpath" : plugin.source().replaceAll(".*[/\\\\]", ""));
        m.put("code", plugin.code());
        m.put("enabled", values.enabled(plugin));
        m.put("loaded", plugin.loaded());
        m.put("restartRequired", restartRequired(plugin));
        logins.problem(id, plugin.descriptor(), global).ifPresent(p -> m.put("problem", p));
        List<String> configured = PluginServices.configured(id, plugin.descriptor(), global, System::getenv, w -> { })
                .stream().map(c -> c.source()).toList();
        List<Map<String, Object>> connections = new ArrayList<>();
        for (UserConnection c : plugin.descriptor().connections()) {
            Map<String, Object> v = new LinkedHashMap<>();
            String source = UserConnection.source(id, c.name());
            v.put("name", c.name());
            v.put("label", c.label());
            v.put("kind", c.kind().name().toLowerCase(Locale.ROOT));
            v.put("perUser", c.perUser());
            v.put("source", source);
            v.put("configured", configured.contains(source));
            connections.add(v);
        }
        m.put("connections", connections);
        Set<String> locked = values.locked(id);
        List<Origin> origins = globalOrigins(id);
        List<Map<String, Object>> fields = new ArrayList<>();
        for (SettingField f : plugin.descriptor().fields()) {
            // one that only the users set is here for its lock
            if (!f.levels().contains(Level.GLOBAL) && !f.levels().contains(Level.USER)) continue;
            Map<String, Object> v = view(f, values.stored(id).path("settings").get(f.key()), origins);
            if (f.levels().contains(Level.USER)) v.put("locked", locked.contains(f.key()));
            fields.add(v);
        }
        m.put("fields", fields);
        return m;
    }

    private boolean restartRequired(PluginCatalog.Entry plugin) {
        boolean enabled = values.enabled(plugin);
        if (enabled != plugin.loaded()) return enabled || plugin.code(); // a loaded plugin is switched off at once
        return enabled && restartFieldsDiffer(plugin, values.atStart(plugin.id()), values.global(plugin.id()));
    }

    private static boolean restartFieldsDiffer(PluginCatalog.Entry plugin, JsonNode a, JsonNode b) {
        ObjectNode left = PluginMerge.merge(plugin.descriptor(), a, List.of());
        ObjectNode right = PluginMerge.merge(plugin.descriptor(), b, List.of());
        return plugin.descriptor().fields().stream().filter(SettingField::restart)
                .anyMatch(f -> !same(left.get(f.key()), right.get(f.key())));
    }

    /** Equal values, whatever the number type they were read as. */
    private static boolean same(JsonNode a, JsonNode b) {
        if (a == null || b == null) return a == b;
        return a.isNumber() && b.isNumber() ? a.decimalValue().compareTo(b.decimalValue()) == 0 : a.equals(b);
    }

    /** The locked keys after the change the body asks for. */
    private Set<String> locks(PluginCatalog.Entry plugin, JsonNode in) {
        Set<String> out = values.locked(plugin.id());
        if (in == null) return out;
        if (!in.isObject()) throw new ApiException(400, "locked must be an object of setting to true or false");
        for (Map.Entry<String, JsonNode> e : in.properties()) {
            SettingField f = field(plugin, e.getKey());
            if (!f.levels().contains(Level.USER)) {
                throw new ApiException(400, "Setting '" + f.key() + "' is not set by the users: there is nothing to lock");
            }
            if (!e.getValue().isBoolean()) throw new ApiException(400, "locked." + f.key() + " must be true or false");
            if (e.getValue().asBoolean()) out.add(f.key());
            else out.remove(f.key());
        }
        return out;
    }

    // ---- roles

    /** {@code GET /api/admin/plugins/_role-order}: the roles whose values win, first to last. */
    public Map<String, Object> roleOrder() {
        List<String> existing = permissions.roles().stream().map(Role::name).toList();
        return Map.of("order", values.order().stream().filter(existing::contains).toList());
    }

    /** {@code PUT /api/admin/plugins/_role-order}. */
    public Map<String, Object> putRoleOrder(Map<String, Object> body) {
        JsonNode order = body(body, Set.of("order")).get("order");
        if (order == null || !order.isArray()) throw new ApiException(400, "order must be a list of role names");
        Set<String> names = new LinkedHashSet<>();
        for (JsonNode n : order) {
            if (!n.isTextual()) throw new ApiException(400, "order must be a list of role names");
            if (permissions.role(n.asText()).isEmpty()) throw new ApiException(400, "Unknown role " + n.asText());
            if (!names.add(n.asText())) throw new ApiException(400, "Role " + n.asText() + " is listed twice");
        }
        return leases.write(LEASE, WHAT, () -> {
            ObjectNode host = values.section(StoredPluginValues.HOST_SECTION);
            if (names.isEmpty()) host.remove("roleOrder");
            else host.set("roleOrder", MAPPER.valueToTree(names));
            values.store(StoredPluginValues.HOST_SECTION, host);
            audit("plugin.role-order", "roles", String.join(", ", names));
            return roleOrder();
        });
    }

    /** {@code GET /api/admin/roles/{role}/plugins}: the plugins with a field a role can set, those fields only. */
    public Map<String, Object> role(String role) {
        knownRole(role);
        return Map.of("plugins", catalog.all().stream().filter(p -> !fields(p, Level.ROLE).isEmpty())
                .map(p -> roleView(role, p)).toList());
    }

    /** {@code PUT /api/admin/roles/{role}/plugins/{id}}. */
    public Map<String, Object> putRole(String role, String id, Map<String, Object> body) {
        knownRole(role);
        PluginCatalog.Entry plugin = known(id);
        JsonNode in = body(body, Set.of("settings")).get("settings");
        return leases.write(LEASE, WHAT, () -> {
            Change change = change(plugin, Level.ROLE, values.roleValues(role, id), in);
            if (change.any()) {
                validate(plugin, PluginMerge.merge(plugin.descriptor(), values.global(id),
                        List.of(new Layer(Level.ROLE, change.next()))));
                ObjectNode host = values.section(StoredPluginValues.HOST_SECTION);
                ObjectNode roles = child(host, "roles");
                ObjectNode own = child(roles, role);
                if (change.next().isEmpty()) own.remove(id);
                else own.set(id, change.next());
                if (own.isEmpty()) roles.remove(role);
                if (roles.isEmpty()) host.remove("roles");
                values.store(StoredPluginValues.HOST_SECTION, host);
                audit("plugin.role-settings", role + "/" + id, String.join("; ", change.done()));
            }
            return roleView(role, plugin);
        });
    }

    private Map<String, Object> roleView(String role, PluginCatalog.Entry plugin) {
        ObjectNode own = values.roleValues(role, plugin.id());
        List<Origin> origins = new ArrayList<>(globalOrigins(plugin.id()));
        origins.add(0, new Origin("role", role, Level.ROLE, own));
        return levelView(plugin, fields(plugin, Level.ROLE).stream().map(f -> view(f, own.get(f.key()), origins)).toList());
    }

    /** The values and the place in the order of a role being deleted. */
    private void forgetRole(String role) {
        leases.write(LEASE, WHAT, () -> {
            ObjectNode host = values.section(StoredPluginValues.HOST_SECTION);
            ObjectNode before = host.deepCopy();
            ObjectNode roles = child(host, "roles");
            roles.remove(role);
            if (roles.isEmpty()) host.remove("roles");
            List<String> order = values.order().stream().filter(r -> !r.equals(role)).toList();
            if (order.isEmpty()) host.remove("roleOrder");
            else host.set("roleOrder", MAPPER.valueToTree(order));
            if (!host.equals(before)) values.store(StoredPluginValues.HOST_SECTION, host);
            return null;
        });
    }

    // ---- users

    /** {@code GET /api/me/plugins}: the running plugins with a field a user can set, those fields only. */
    public Map<String, Object> mine(Principal user) {
        signedIn(user);
        return Map.of("plugins", catalog.all().stream().filter(p -> catalog.running(p.id()) && !fields(p, Level.USER).isEmpty())
                .map(p -> userView(user, p)).toList());
    }

    /** {@code PUT /api/me/plugins/{id}}: 403 for the value of a locked field; its reset is allowed. */
    public Map<String, Object> putMine(String id, Map<String, Object> body, Principal user) {
        signedIn(user);
        PluginCatalog.Entry plugin = known(id);
        if (!catalog.running(id)) throw new ApiException(404, "Unknown plugin " + id);
        JsonNode in = body(body, Set.of("settings")).get("settings");
        return leases.write(LEASE + ":" + user.id(), WHAT, () -> {
            Change change = change(plugin, Level.USER, values.userValues(id, user.id()), in);
            Set<String> locked = values.locked(id);
            for (String key : change.set()) {
                if (locked.contains(key)) {
                    throw new ApiException(403, "Setting '" + key + "' (" + field(plugin, key).label()
                            + ") is locked by the administrator");
                }
            }
            if (change.any()) {
                List<Layer> layers = new ArrayList<>(values.roleLayers(id, user.roles()));
                ObjectNode used = change.next().deepCopy();
                used.remove(locked);
                layers.add(new Layer(Level.USER, used));
                validate(plugin, PluginMerge.merge(plugin.descriptor(), values.global(id), layers));
                values.putUserValues(id, user.id(), change.next());
            }
            return userView(user, plugin);
        });
    }

    private Map<String, Object> userView(Principal user, PluginCatalog.Entry plugin) {
        String id = plugin.id();
        Set<String> locked = values.locked(id);
        ObjectNode own = values.userValues(id, user.id());
        own.remove(locked);
        List<Origin> origins = new ArrayList<>();
        origins.add(new Origin("user", null, Level.USER, own));
        for (String role : values.sorted(user.roles())) {
            origins.add(new Origin("role", role, Level.ROLE, values.roleValues(role, id)));
        }
        origins.addAll(globalOrigins(id));
        return levelView(plugin, fields(plugin, Level.USER).stream().map(f -> {
            Map<String, Object> v = view(f, own.get(f.key()), origins);
            v.put("locked", locked.contains(f.key()));
            return v;
        }).toList());
    }

    // ---- a change

    /** @param next the values the level sets after the change */
    private record Change(ObjectNode next, List<String> set, List<String> reset) {
        boolean any() {
            return !set.isEmpty() || !reset.isEmpty();
        }

        /** The names of the keys, never their values. */
        List<String> done() {
            List<String> out = new ArrayList<>();
            if (!set.isEmpty()) out.add("set: " + String.join(", ", set));
            if (!reset.isEmpty()) out.add("reset: " + String.join(", ", reset));
            return out;
        }
    }

    private Change change(PluginCatalog.Entry plugin, Level level, JsonNode now, JsonNode in) {
        ObjectNode next = now instanceof ObjectNode o ? o.deepCopy() : MAPPER.createObjectNode();
        Change out = new Change(next, new ArrayList<>(), new ArrayList<>());
        if (in == null) return out;
        if (!in.isObject()) throw new ApiException(400, "settings must be an object");
        for (Map.Entry<String, JsonNode> e : in.properties()) {
            SettingField f = field(plugin, e.getKey());
            if (!f.levels().contains(level)) {
                throw new ApiException(400, "Setting '" + f.key() + "' cannot be set " + switch (level) {
                    case GLOBAL -> "for everybody";
                    case ROLE -> "for a role";
                    case USER -> "by a user";
                });
            }
            if (e.getValue().isNull()) {
                next.remove(f.key());
                out.reset().add(f.key());
                continue;
            }
            refused(() -> f.check(e.getValue()));
            if (f.type() == SettingField.Type.SECRET_REF) refuseUnlistedVariable(e.getValue().asText().substring(ENV.length()));
            next.set(f.key(), e.getValue());
            out.set().add(f.key());
        }
        return out;
    }

    private void refuseUnlistedVariable(String name) {
        if (!Wildcard.matchesAny(config.envAllow(), name)) { // the same answer whether the variable exists or not
            throw new ApiException(400, "The environment variable " + name + " may not be referenced here: "
                    + "only the names allowed by jllm.admin.provider-env-allow");
        }
    }

    private void validate(PluginCatalog.Entry plugin, ObjectNode merged) {
        refused(() -> catalog.validate(plugin.id(), merged));
    }

    private static void refused(Runnable check) {
        try {
            check.run();
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, e.getMessage() == null ? "Not a valid value" : e.getMessage());
        }
    }

    // ---- views

    /** Where a value can come from, the strongest first in a list. */
    private record Origin(String name, String role, Level level, JsonNode values) {
    }

    private List<Origin> globalOrigins(String id) {
        return List.of(new Origin("global", null, Level.GLOBAL, values.stored(id).path("settings")),
                new Origin("file", null, Level.GLOBAL, values.files(id)));
    }

    private static Map<String, Object> levelView(PluginCatalog.Entry plugin, List<Map<String, Object>> fields) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", plugin.id());
        m.put("description", plugin.descriptor().description());
        m.put("fields", fields);
        return m;
    }

    private static Map<String, Object> view(SettingField f, JsonNode own, List<Origin> origins) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", f.key());
        m.put("type", f.type().name());
        m.put("label", f.label());
        if (f.help() != null) m.put("help", f.help());
        if (f.defaultValue() != null) m.put("default", plain(f, f.defaultValue()));
        m.put("options", f.options());
        if (f.min() != null) m.put("min", bound(f.min()));
        if (f.max() != null) m.put("max", bound(f.max()));
        m.put("levels", f.levels().stream().sorted().map(Level::name).toList());
        m.put("restart", f.restart());
        if (own != null && !own.isNull()) m.put("value", plain(f, own));
        for (Origin o : origins) {
            JsonNode v = o.values().get(f.key());
            // a global value counts whatever the field declares, as when the plugin reads it
            if (v == null || v.isNull() || o.level() != Level.GLOBAL && !f.levels().contains(o.level())) continue;
            m.put("effective", plain(f, v));
            m.put("origin", o.name());
            if (o.role() != null) m.put("originRole", o.role());
            return m;
        }
        if (f.defaultValue() != null) m.put("effective", plain(f, f.defaultValue()));
        m.put("origin", "default");
        return m;
    }

    private static Object bound(Double d) {
        return d == Math.rint(d) && Math.abs(d) < 1L << 53 ? (Object) d.longValue() : d;
    }

    /** The value as the API answers it; a secret written in a settings file instead of its reference is not shown. */
    private static Object plain(SettingField f, JsonNode v) {
        if (f.type() == SettingField.Type.SECRET_REF && !v.asText().startsWith(ENV)) return "***";
        return MAPPER.convertValue(v, Object.class);
    }

    // ---- small checks

    private static List<SettingField> fields(PluginCatalog.Entry plugin, Level level) {
        return plugin.descriptor().fields().stream().filter(f -> f.levels().contains(level)).toList();
    }

    private PluginCatalog.Entry known(String id) {
        return catalog.find(id).orElseThrow(() -> new ApiException(404, "Unknown plugin " + id));
    }

    private void knownRole(String role) {
        if (permissions.role(role).isEmpty()) throw new ApiException(404, "Unknown role " + role);
    }

    private static SettingField field(PluginCatalog.Entry plugin, String key) {
        return plugin.descriptor().field(key).orElseThrow(() -> new ApiException(400, "Plugin " + plugin.id()
                + " has no setting '" + key + "'"));
    }

    private static void signedIn(Principal user) {
        if (user == null) throw new ApiException(401, "Sign in first");
    }

    private static ObjectNode body(Map<String, Object> body, Set<String> keys) {
        ObjectNode in = body == null ? MAPPER.createObjectNode() : MAPPER.valueToTree(body);
        for (Map.Entry<String, JsonNode> e : in.properties()) {
            if (!keys.contains(e.getKey())) throw new ApiException(400, "Unknown field '" + e.getKey() + "'");
        }
        return in;
    }

    private static ObjectNode child(ObjectNode parent, String key) {
        return parent.get(key) instanceof ObjectNode o ? o : parent.putObject(key);
    }

    private void audit(String action, String target, String detail) {
        AdminAudit.emit(harness, AdminAudit.actor(), action, target, detail);
    }
}
