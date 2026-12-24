package org.kendar.llm.harness.plugin;

import com.fasterxml.jackson.databind.JsonNode;
import org.kendar.llm.harness.auth.ChatPrincipals;
import org.kendar.llm.harness.auth.HarnessPrincipal;
import org.kendar.llm.harness.auth.LoginRequiredException;
import org.kendar.llm.harness.auth.OAuthSources;
import org.kendar.llm.harness.auth.PluginConnection;
import org.kendar.llm.harness.settings.OAuthSettings;
import org.kendar.llm.harness.tools.ToolContext;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

/**
 * The settings and the connections the host gives one plugin. What they need ({@link PluginValues},
 * {@link ChatPrincipals}, {@link OAuthSources}) is looked up at each call: it is published after the plugins are installed.
 */
public final class PluginServices implements PluginSettings, PluginConnections {

    private final String id;
    private final PluginDescriptor descriptor;
    private final JsonNode installed;
    private final ServiceRegistry services;

    /** @param installed the global values the plugin is installed with */
    public PluginServices(String id, PluginDescriptor descriptor, JsonNode installed, ServiceRegistry services) {
        this.id = id;
        this.descriptor = descriptor;
        this.installed = installed.deepCopy();
        this.services = services;
    }

    // ---- who

    private HarnessPrincipal of(String chatId) {
        return services.lookup(ChatPrincipals.class).map(c -> c.principalOf(chatId)).orElse(null);
    }

    private static String chat(ToolContext ctx) {
        return ctx == null ? null : ctx.chatId();
    }

    private static HarnessPrincipal of(WebRequest r) {
        return new HarnessPrincipal(r.user(), r.roles(), Map.of());
    }

    // ---- settings

    @Override
    public JsonNode effective(ToolContext ctx) {
        return effective(chat(ctx));
    }

    @Override
    public JsonNode effective(String chatId) {
        return effective(of(chatId));
    }

    @Override
    public JsonNode effective(WebRequest request) {
        return effective(of(request));
    }

    private JsonNode effective(HarnessPrincipal user) {
        PluginValues values = services.lookup(PluginValues.class).orElse(null);
        if (values == null) return PluginMerge.merge(descriptor, installed, List.of());
        var out = PluginMerge.merge(descriptor, values.global(id), values.overrides(id, user == null ? null : user.id(),
                user == null ? Set.of() : user.roles()));
        for (SettingField f : descriptor.fields()) {
            if (!f.restart()) continue; // what install() read is what the plugin runs with
            JsonNode v = installed.get(f.key());
            if (v == null || v.isNull()) v = f.defaultValue();
            if (v == null) out.remove(f.key());
            else out.set(f.key(), v.deepCopy());
        }
        return out;
    }

    // ---- connections

    @Override
    public Map<String, String> headers(ToolContext ctx, String connection) {
        return headers(of(chat(ctx)), connection);
    }

    @Override
    public Map<String, String> headers(String chatId, String connection) {
        return headers(of(chatId), connection);
    }

    @Override
    public Map<String, String> headers(WebRequest request, String connection) {
        return headers(of(request), connection);
    }

    @Override
    public void unauthorized(ToolContext ctx, String connection) {
        unauthorized(of(chat(ctx)), connection);
    }

    @Override
    public void unauthorized(WebRequest request, String connection) {
        unauthorized(of(request), connection);
    }

    private Map<String, String> headers(HarnessPrincipal user, String connection) {
        OAuthSources sources = sources(user, connection);
        return sources.resolver().headers(user, UserConnection.source(id, connection));
    }

    private void unauthorized(HarnessPrincipal user, String connection) {
        OAuthSources sources = sources(user, connection);
        sources.resolver().onUnauthorized(user, UserConnection.source(id, connection));
    }

    private OAuthSources sources(HarnessPrincipal user, String connection) {
        UserConnection c = descriptor.connection(connection).orElseThrow(() -> new IllegalArgumentException(
                "Plugin '" + id + "' declares no connection '" + connection + "'"));
        String source = UserConnection.source(id, connection);
        OAuthSources sources = services.lookup(OAuthSources.class).orElse(null);
        if (sources == null || !sources.resolver().handles(source)) {
            throw new IllegalStateException("The connection '" + c.label() + "' of plugin '" + id
                    + "' is not configured: ask the administrator");
        }
        // without a user the key would be that of the shared login: never on a host with users
        if (c.perUser() && (user == null || user.id() == null) && sources.resolver().callerRequired()) {
            throw new LoginRequiredException(source);
        }
        return sources;
    }

    // ---- what the administrator configured

    /**
     * The connections of a plugin that can work with its settings. One without the address of an authorization server, or
     * whose secret variable is not set, is left out with a warning.
     *
     * @param settings the global values
     * @param env      reads an environment variable
     */
    public static List<PluginConnection> configured(String id, PluginDescriptor descriptor, JsonNode settings,
                                                    UnaryOperator<String> env, Consumer<String> warnings) {
        List<PluginConnection> out = new ArrayList<>();
        JsonNode values = PluginMerge.merge(descriptor, settings, List.of());
        for (UserConnection c : descriptor.connections()) {
            if (c.kind() == UserConnection.Kind.TOKEN) {
                out.add(new PluginConnection(id, c, null));
                continue;
            }
            String what = "connection '" + c.name() + "' of plugin '" + id + "'";
            if (text(values, c, "Issuer") == null && text(values, c, "TokenUrl") == null) {
                warnings.accept(what + " is not configured: set its issuer or its token URL");
                continue;
            }
            String ref = text(values, c, "ClientSecret");
            String secret = null;
            if (ref != null) {
                secret = ref.startsWith("env:") ? env.apply(ref.substring(4)) : null;
                if (secret == null || secret.isBlank()) {
                    warnings.accept(what + " is not usable: the client secret must name a variable that is set (env:NAME)");
                    continue;
                }
            }
            List<String> scopes = new ArrayList<>();
            values.path(c.name() + "Scopes").forEach(s -> scopes.add(s.asText()));
            out.add(new PluginConnection(id, c, new OAuthSettings(text(values, c, "Flow"), text(values, c, "Issuer"),
                    text(values, c, "AuthorizationUrl"), text(values, c, "TokenUrl"), text(values, c, "DeviceUrl"),
                    text(values, c, "ClientId"), secret, scopes, Map.of(), c.perUser(), null, null, null)));
        }
        return out;
    }

    private static String text(JsonNode values, UserConnection c, String suffix) {
        String s = values.path(c.name() + suffix).asText("");
        return s.isBlank() ? null : s.strip();
    }
}
