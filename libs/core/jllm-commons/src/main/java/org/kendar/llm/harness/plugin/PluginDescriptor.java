package org.kendar.llm.harness.plugin;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * What a plugin exposes to the host's screens.
 *
 * @param description one or two sentences, never blank
 * @param settings    the fields the host draws; empty when there is nothing to set
 * @param connections the logins of the users; empty when there is none
 * @param menu        the entries in the main menu; null when there is none
 */
public record PluginDescriptor(String description, List<SettingField> settings, List<UserConnection> connections,
                               PluginMenu menu) {

    public PluginDescriptor {
        if (description == null || description.isBlank()) {
            throw new IllegalArgumentException("A plugin needs a description");
        }
        settings = settings == null ? List.of() : List.copyOf(settings);
        connections = connections == null ? List.of() : List.copyOf(connections);
        Set<String> seen = new HashSet<>();
        for (SettingField f : settings) {
            if (!seen.add(f.key())) throw new IllegalArgumentException("Two settings have the key '" + f.key() + "'");
        }
        seen.clear();
        for (UserConnection c : connections) {
            if (!seen.add(c.name())) throw new IllegalArgumentException("Two connections have the name '" + c.name() + "'");
        }
    }

    /** A plugin without settings, connections and menu. */
    public static PluginDescriptor of(String description) {
        return new PluginDescriptor(description, null, null, null);
    }

    /**
     * Every field an administrator sets: the plugin's own, then those of its {@linkplain UserConnection#settings()
     * connections}. A plugin that declares a field with the key of a connection field replaces it (to give it a
     * default, for example).
     */
    public List<SettingField> fields() {
        List<SettingField> out = new ArrayList<>(settings);
        for (UserConnection c : connections) {
            for (SettingField f : c.settings()) {
                if (out.stream().noneMatch(o -> o.key().equals(f.key()))) out.add(f);
            }
        }
        return List.copyOf(out);
    }

    public Optional<SettingField> field(String key) {
        return fields().stream().filter(f -> f.key().equals(key)).findFirst();
    }

    public Optional<UserConnection> connection(String name) {
        return connections.stream().filter(c -> c.name().equals(name)).findFirst();
    }
}
