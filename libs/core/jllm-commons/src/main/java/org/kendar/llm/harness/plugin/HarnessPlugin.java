package org.kendar.llm.harness.plugin;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * A bundle of tools, hooks and commands installed in one call: {@code builder.plugin(new MyPlugin())}. Override
 * whichever {@code install} method is needed.
 */
public interface HarnessPlugin extends JllmPlugin {

    default void install(PluginRegistrar registrar) {
    }

    /**
     * Runs once, when the harness is built.
     *
     * @param settings the global values, {@code plugins.<id>.settings}; an empty object when absent. The values of a role
     *                 or a user, and later changes, come from {@link PluginRegistrar#pluginSettings()}
     */
    default void install(PluginRegistrar registrar, JsonNode settings) {
        install(registrar);
    }
}
