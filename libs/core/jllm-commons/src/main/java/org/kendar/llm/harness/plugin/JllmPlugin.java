package org.kendar.llm.harness.plugin;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.regex.Pattern;

/**
 * What every plugin says about itself, whatever it extends. The three methods must work on a plugin that is only
 * discovered, never installed: the setup wizard and the administration page call them before anything runs.
 */
public interface JllmPlugin {

    /** Allowed ids. */
    Pattern ID_PATTERN = Pattern.compile("[a-z][a-z0-9-]{1,31}");

    /** The unique id, matching {@link #ID_PATTERN}; the key of the plugin under {@code plugins} in the settings. */
    String id();

    /** The description, the settings, the user connections and the page. Always the same answer. */
    PluginDescriptor describe();

    /**
     * Checks what the declaration of the fields cannot say. The host has already checked each value against its
     * {@link SettingField}.
     *
     * @param settings the merged values, defaults included, whatever the level being saved
     * @throws IllegalArgumentException with the message to show when the settings are not valid
     */
    default void validateSettings(JsonNode settings) {
    }
}
