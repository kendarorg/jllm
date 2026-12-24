package org.kendar.llm.harness.plugin;

import java.util.List;
import java.util.regex.Pattern;

/**
 * An account the plugin uses on another system. The host logs the user in and keeps the token; the plugin gets the
 * headers of a call from {@link PluginConnections}.
 *
 * @param name    1-32 letters and digits, starting with a lower case letter; the prefix of its {@link #settings()}
 * @param label   the name shown to the user
 * @param kind    a login, or a token the user pastes
 * @param perUser every user has their own; false: one login shared by every user, made by the administrator
 */
public record UserConnection(String name, String label, Kind kind, boolean perUser) {

    public enum Kind {
        OAUTH,
        TOKEN
    }

    private static final Pattern NAME = Pattern.compile("[a-z][A-Za-z0-9]{0,31}");

    public UserConnection {
        if (name == null || !NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("Invalid connection name '" + name + "'");
        }
        if (kind == null) throw new IllegalArgumentException("Connection '" + name + "' has no kind");
        label = label == null || label.isBlank() ? name : label;
    }

    /** The name in the token store and in the login endpoints. */
    public static String source(String pluginId, String connection) {
        return "plugin:" + pluginId + ":" + connection;
    }

    /**
     * The fields the host adds to the settings of the plugin, for the administrator: the client and the endpoints of an
     * {@link Kind#OAUTH} connection ({@code <name>ClientId}, {@code <name>ClientSecret}, ...); none for a token.
     */
    public List<SettingField> settings() {
        if (kind == Kind.TOKEN) return List.of();
        return List.of(
                field("ClientId", SettingField.Type.STRING, "client id", "Empty: the client registers itself, when the "
                        + "issuer allows it"),
                field("ClientSecret", SettingField.Type.SECRET_REF, "client secret",
                        "env:NAME, an environment variable of the server. Empty: a public client"),
                field("Issuer", SettingField.Type.STRING, "issuer",
                        "The authorization server: its metadata gives the addresses below"),
                field("AuthorizationUrl", SettingField.Type.STRING, "authorization URL", "Wins over the issuer"),
                field("TokenUrl", SettingField.Type.STRING, "token URL", "Wins over the issuer"),
                field("DeviceUrl", SettingField.Type.STRING, "device authorization URL",
                        "Only for the device_code flow; wins over the issuer"),
                field("Scopes", SettingField.Type.STRING_LIST, "scopes", null),
                new SettingField(name + "Flow", SettingField.Type.ENUM, label + ": flow",
                        "authorization_code sends the browser to the authorization server and back",
                        com.fasterxml.jackson.databind.node.TextNode.valueOf("authorization_code"),
                        List.of("authorization_code", "device_code"), null, null, null, true));
    }

    private SettingField field(String suffix, SettingField.Type type, String what, String help) {
        return new SettingField(name + suffix, type, label + ": " + what, help, null, null, null, null, null, true);
    }
}
