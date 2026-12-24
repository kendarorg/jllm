package org.kendar.llm.web.commons.plugins;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.plugin.PluginCatalog;
import org.kendar.llm.harness.plugin.PluginStorage;
import org.kendar.llm.harness.plugin.PluginStorages;
import org.kendar.llm.harness.plugin.PluginSwitch;
import org.kendar.llm.harness.plugin.PluginValues;
import org.kendar.llm.harness.plugin.ServiceRegistry;
import org.kendar.llm.harness.plugin.SettingField;
import org.kendar.llm.harness.settings.HarnessSettings;
import org.kendar.llm.harness.settings.SettingsSink;
import org.kendar.llm.harness.settings.SettingsSource;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * The values of the plugin settings. The base is fixed at the start: the settings files, the {@code jllm.plugins}
 * properties, then the untrusted policy of the {@code js} plugin. What an administrator stores is read at each call
 * (a snapshot in memory, which {@link org.kendar.llm.web.commons.ClusterSettings} keeps the same on every node) and
 * replaces the base key by key, each key whole. Stored values are used as written: no {@code ${ENV}} expansion.
 * <ul>
 *     <li>section {@value #SECTION}: {@code {<id>: {enabled, settings: {<key>: <value>}}}}, the global values;</li>
 *     <li>host section {@code web.plugins}: {@code {roles: {<role>: {<id>: {<key>: <value>}}}, roleOrder: [<role>],
 *     locks: {<id>: [<key>]}}};</li>
 *     <li>plugin storage, area {@value #AREA}: one document per user and plugin, the user's values.</li>
 * </ul>
 */
public final class StoredPluginValues implements PluginValues, PluginSwitch {

    /** The section of the global values. */
    public static final String SECTION = "plugins";
    /** The host section of the values of the roles, their order and the locks. */
    public static final String HOST_SECTION = SettingsSink.HOST_PREFIX + "plugins";
    /** The storage area of the users' values. No plugin can have this id. */
    public static final String AREA = "_settings";
    private static final String DOC = "settings";
    private static final JsonNodeFactory F = JsonNodeFactory.instance;

    private final JsonNode base;
    private final JsonNode shown;
    private final SettingsSink sink;
    private final PluginStorages storages;
    private final ServiceRegistry services;
    private final ObjectNode storedAtStart;

    /**
     * @param base     the {@code plugins} object of the settings files and the properties; may be null
     * @param raw      the same before the {@code ${ENV}} references were expanded: what the screens show
     * @param sink     the stored settings; null: only the base
     * @param storages where the users' values are; not the {@linkplain #guarded guarded} one the plugins get
     */
    public StoredPluginValues(JsonNode base, JsonNode raw, SettingsSink sink, PluginStorages storages,
                              ServiceRegistry services) {
        this.base = object(base);
        this.shown = object(raw);
        this.sink = sink;
        this.storages = storages;
        this.services = services;
        this.storedAtStart = section(SECTION);
    }

    /** The {@code plugins} objects of the layers put together, without expanding anything. */
    public static JsonNode raw(SettingsSource layers) {
        HarnessSettings out = HarnessSettings.empty();
        for (var layer : layers.layers()) {
            for (Map.Entry<String, JsonNode> e : object(layer.tree().path(SECTION)).properties()) {
                if (e.getValue().path("settings").isObject()) out = out.withPlugin(e.getKey(), null, e.getValue().get("settings"));
            }
        }
        return out.plugins();
    }

    /** The storages given to the plugins: all but the area of the users' settings. */
    public static PluginStorages guarded(PluginStorages all) {
        return new PluginStorages() {
            @Override
            public PluginStorage forPlugin(String pluginId) {
                if (AREA.equals(pluginId)) throw new IllegalArgumentException("The storage area " + AREA + " belongs to the host");
                return all.forPlugin(pluginId);
            }

            @Override
            public List<Doc> documentsOf(String owner) {
                return all.documentsOf(owner);
            }

            @Override
            public int deleteOwner(String owner) {
                return all.deleteOwner(owner);
            }

            @Override
            public List<Entry> allDocuments() {
                return all.allDocuments();
            }
        };
    }

    // ---- global values

    /** The {@code plugins} object the harness starts with. */
    public ObjectNode atStart() {
        ObjectNode out = ((ObjectNode) base).deepCopy();
        for (Map.Entry<String, JsonNode> e : storedAtStart.properties()) {
            ObjectNode entry = out.get(e.getKey()) instanceof ObjectNode o ? o : out.putObject(e.getKey());
            if (e.getValue().path("enabled").isBoolean()) entry.set("enabled", e.getValue().get("enabled"));
            ObjectNode settings = combine(entry.path("settings"), e.getValue().path("settings"));
            if (!settings.isEmpty()) entry.set("settings", settings);
        }
        return out;
    }

    /** The global values the plugin was started with. */
    ObjectNode atStart(String id) {
        return withDefaults(id, combine(base.path(id).path("settings"), storedAtStart.path(id).path("settings")));
    }

    @Override
    public ObjectNode global(String id) {
        return global(id, stored(id).path("settings"));
    }

    /** The global values if {@code stored} were what the administrator stored. */
    ObjectNode global(String id, JsonNode stored) {
        return withDefaults(id, combine(base.path(id).path("settings"), stored));
    }

    /** The values of the settings files and the properties as they are written there. */
    ObjectNode files(String id) {
        return withDefaults(id, combine(shown.path(id).path("settings"), null));
    }

    /** What an administrator stored for the plugin: {@code {enabled?, settings?}}. */
    ObjectNode stored(String id) {
        return section(SECTION).get(id) instanceof ObjectNode o ? o : F.objectNode();
    }

    /** What the application passes itself (audit, limits) runs until a restart, whatever the switch says. */
    @Override
    public boolean on(String pluginId) {
        return PluginCatalog.of(services).find(pluginId).map(p -> p.code() || enabled(p)).orElse(true);
    }

    /** Whether the administrator wants the plugin on; a plugin that is not loaded needs a restart for it. */
    boolean enabled(PluginCatalog.Entry plugin) {
        JsonNode own = stored(plugin.id()).path("enabled");
        return own.isBoolean() ? own.asBoolean() : enabledInFiles(plugin);
    }

    boolean enabledInFiles(PluginCatalog.Entry plugin) {
        JsonNode e = base.path(plugin.id()).get("enabled");
        return e == null ? plugin.code() : e.asBoolean(false);
    }

    /** The web host serves untrusted users: scripts run under the untrusted policy unless something names another. */
    private static ObjectNode withDefaults(String id, ObjectNode values) {
        if ("js".equals(id) && !values.has("policy")) values.put("policy", "untrusted");
        return values;
    }

    private static ObjectNode combine(JsonNode under, JsonNode over) {
        ObjectNode out = object(under).deepCopy();
        for (Map.Entry<String, JsonNode> e : object(over).properties()) {
            if (!e.getValue().isNull()) out.set(e.getKey(), e.getValue().deepCopy());
        }
        return out;
    }

    // ---- roles, users, locks

    @Override
    public List<Layer> overrides(String id, String user, Set<String> roles) {
        List<Layer> out = new ArrayList<>(roleLayers(id, roles));
        if (user != null && declaresUserFields(id)) {
            ObjectNode own = userValues(id, user);
            own.remove(locked(id));
            if (!own.isEmpty()) out.add(new Layer(SettingField.Level.USER, own));
        }
        return out;
    }

    /** What the roles set, the winner last. */
    List<Layer> roleLayers(String id, Collection<String> roles) {
        List<Layer> out = new ArrayList<>();
        if (roles == null || roles.isEmpty()) return out;
        JsonNode host = section(HOST_SECTION);
        for (String role : sorted(host, roles)) {
            if (host.path("roles").path(role).get(id) instanceof ObjectNode v) {
                out.add(0, new Layer(SettingField.Level.ROLE, v));
            }
        }
        return out;
    }

    /** The roles, the winner first: the administrator's order, then the others by name. */
    List<String> sorted(Collection<String> roles) {
        return sorted(section(HOST_SECTION), roles);
    }

    private static List<String> sorted(JsonNode host, Collection<String> roles) {
        List<String> order = order(host);
        return roles.stream().distinct().sorted(Comparator.comparingInt((String r) -> {
            int at = order.indexOf(r);
            return at < 0 ? Integer.MAX_VALUE : at;
        }).thenComparing(Comparator.naturalOrder())).toList();
    }

    /** The stored order of the roles, the winner first. */
    List<String> order() {
        return order(section(HOST_SECTION));
    }

    private static List<String> order(JsonNode host) {
        List<String> out = new ArrayList<>();
        host.path("roleOrder").forEach(r -> out.add(r.asText()));
        return out;
    }

    ObjectNode roleValues(String role, String id) {
        return section(HOST_SECTION).path("roles").path(role).get(id) instanceof ObjectNode o ? o : F.objectNode();
    }

    /** The keys of the plugin the users cannot set now. */
    Set<String> locked(String id) {
        Set<String> out = new TreeSet<>();
        section(HOST_SECTION).path("locks").path(id).forEach(k -> out.add(k.asText()));
        return out;
    }

    ObjectNode userValues(String id, String user) {
        return storages.forPlugin(AREA).get(user, id, DOC).orElse(null) instanceof ObjectNode o ? o : F.objectNode();
    }

    void putUserValues(String id, String user, ObjectNode values) {
        if (PluginStorage.GLOBAL.equals(user)) throw new IllegalArgumentException("Not a user: " + user);
        if (values.isEmpty()) storages.forPlugin(AREA).delete(user, id, DOC);
        else storages.forPlugin(AREA).put(user, id, DOC, values);
    }

    /** Whether to read the user's document at all: most plugins have nothing a user can set. */
    private boolean declaresUserFields(String id) {
        return PluginCatalog.of(services).find(id).map(e -> e.descriptor().fields().stream()
                .anyMatch(f -> f.levels().contains(SettingField.Level.USER))).orElse(true);
    }

    // ---- sections

    /** A copy of a stored section; an empty object when there is none. */
    ObjectNode section(String name) {
        return sink != null && sink.get(name).orElse(null) instanceof ObjectNode o ? o : F.objectNode();
    }

    /** Stores a section; an empty one is removed. */
    void store(String name, ObjectNode value) {
        if (value.isEmpty()) sink.remove(name);
        else sink.put(name, value);
    }

    private static ObjectNode object(JsonNode n) {
        return n instanceof ObjectNode o ? o : F.objectNode();
    }
}
