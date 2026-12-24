package org.kendar.llm.harness.plugin;

/**
 * Whether a loaded plugin may be used now. Published in the {@link ServiceRegistry} by a host whose administrator can
 * switch plugins while it runs. A plugin that is off stays loaded: its tools, commands, hooks, document readers and web
 * endpoints refuse, and work again when it is back on. The tools stay in the list the model sees, so the switch never
 * breaks a prompt cache. A plugin that was off at the start is not loaded and needs a restart to be switched on.
 */
@FunctionalInterface
public interface PluginSwitch {

    boolean on(String pluginId);

    /** Asks the host's switch; a host without one never switches a plugin off. */
    static boolean isOn(ServiceRegistry services, String pluginId) {
        return services.lookup(PluginSwitch.class).map(s -> s.on(pluginId)).orElse(true);
    }

    /** What a refused caller is told. */
    static String refusal(String pluginId) {
        return "The plugin '" + pluginId + "' is switched off by the administrator";
    }
}
