package org.kendar.llm.harness.auth;

import org.kendar.llm.harness.plugin.UserConnection;
import org.kendar.llm.harness.settings.OAuthSettings;

/**
 * A connection a loaded plugin declares, with what the administrator configured for it.
 *
 * @param pluginId   the plugin
 * @param connection its declaration
 * @param oauth      the client and the endpoints; null for a {@link UserConnection.Kind#TOKEN}
 */
public record PluginConnection(String pluginId, UserConnection connection, OAuthSettings oauth) {

    public PluginConnection {
        if ((connection.kind() == UserConnection.Kind.OAUTH) != (oauth != null)) {
            throw new IllegalArgumentException("Connection '" + connection.name() + "' of plugin " + pluginId
                    + ": an OAuth connection, and nothing else, has oauth settings");
        }
    }

    /** {@code plugin:<id>:<name>}. */
    public String source() {
        return UserConnection.source(pluginId, connection.name());
    }

    /** Whether the login sends the browser back to this server. */
    public boolean needsRedirect() {
        return oauth != null && OAuthSettings.AUTHORIZATION_CODE.equals(oauth.effectiveFlow());
    }
}
