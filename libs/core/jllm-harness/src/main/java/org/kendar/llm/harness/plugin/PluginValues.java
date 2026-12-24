package org.kendar.llm.harness.plugin;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;
import java.util.Set;

/**
 * Where a host keeps the values an administrator and the users change at runtime. Published in the
 * {@link ServiceRegistry}; without it a plugin keeps the values it was installed with.
 */
public interface PluginValues {

    /** The values one level sets. */
    record Layer(SettingField.Level level, JsonNode values) {
    }

    /** The global values as they are now (the settings files, and what an administrator stored over them). */
    JsonNode global(String pluginId);

    /**
     * What the roles and the user set, the winner last.
     *
     * @param user  null when nobody is behind the call
     * @param roles the roles of the user
     */
    List<Layer> overrides(String pluginId, String user, Set<String> roles);
}
