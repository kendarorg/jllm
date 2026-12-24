package org.kendar.llm.harness.auth;

import org.kendar.llm.harness.settings.OAuthSettings;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.kendar.llm.harness.llm.ProviderSettings;
import org.kendar.llm.harness.settings.McpServerSettings;
import org.kendar.llm.harness.settings.RestApiSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.http.HttpClient;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The OAuth sources of a harness, built from the settings: the REST APIs with {@code oauth}, the MCP servers with
 * {@code oauth}, and the providers with {@code userAuth} ({@code provider:<name>}, per user; with client_credentials also a shared service token). Gives the logins {@code /login} runs, and the resolver that adds the caller's token to each call
 * (REST APIs, and MCP servers whose calls are per user).
 */
public final class OAuthSources {

    private static final Logger log = LoggerFactory.getLogger(OAuthSources.class);

    private final OAuthCredentialResolver resolver;
    private volatile Map<String, OAuthLogin> logins;
    private final Map<String, RestOAuthLogin> apis;
    private final Map<String, Boolean> mcpPerUser;
    private volatile Map<String, OAuthLogin> providers;
    private volatile Map<String, ProviderSettings> providerSettings;
    private volatile Map<String, PluginConnection> plugins = Map.of();
    private final HttpClient http;
    private final ObjectMapper mapper;

    private OAuthSources(OAuthCredentialResolver resolver, Map<String, OAuthLogin> logins,
                         Map<String, RestOAuthLogin> apis, Map<String, Boolean> mcpPerUser,
                         Map<String, OAuthLogin> providers, Map<String, ProviderSettings> providerSettings,
                         HttpClient http, ObjectMapper mapper) {
        this.http = http;
        this.mapper = mapper;
        this.providers = providers;
        this.providerSettings = providerSettings;
        this.resolver = resolver;
        this.logins = logins;
        this.apis = apis;
        this.mcpPerUser = mcpPerUser;
    }

    /**
     * @param multiUser the harness serves several users: MCP servers with oauth default to per-user tokens
     * @throws IllegalStateException naming the API when an active API declares oauth without any endpoint (no
     *                               tokenUrl, no issuer, no oauth2 scheme in the spec)
     */
    public static OAuthSources from(List<RestApiSettings> restApis, List<McpServerSettings> mcpServers,
                                    List<ProviderSettings> providerList, TokenStore store, HttpClient http, ObjectMapper mapper,
                                    boolean multiUser) {
        List<OAuthCredentialResolver.Source> sources = new ArrayList<>();
        Map<String, OAuthLogin> logins = new LinkedHashMap<>();
        Map<String, RestOAuthLogin> apis = new LinkedHashMap<>();
        Map<String, Boolean> mcpPerUser = new LinkedHashMap<>();
        for (RestApiSettings a : restApis) {
            if (a.oauth() == null) continue;
            RestOAuthLogin login = new RestOAuthLogin(a, http, mapper);
            if (a.active() && blank(a.oauth().tokenUrl()) && blank(a.oauth().issuer())) {
                login.endpoints(); // only the spec can give them: fail at startup, not at the first call
            }
            if (a.headers().keySet().stream().anyMatch(h -> h.equalsIgnoreCase(a.oauth().effectiveHeader()))) {
                log.warn("REST API '{}': headers.{} is replaced by the OAuth token", a.name(), a.oauth().effectiveHeader());
            }
            apis.put(a.source(), login);
            if (login.clientCredentials()) {
                sources.add(new OAuthCredentialResolver.Source(a.source(), login, false, login::clientCredentialsToken,
                        login::header));
            } else {
                sources.add(new OAuthCredentialResolver.Source(a.source(), login, login.perUser(), null, null));
                logins.put(a.source(), login);
            }
        }
        for (McpServerSettings m : mcpServers) {
            if (m.isStdio() || !Boolean.TRUE.equals(m.oauth())) continue;
            McpOAuthLogin login = new McpOAuthLogin(m.name(), m.url(), http, mapper);
            logins.put(login.name(), login);
            boolean perUser = m.perUserOAuth(multiUser);
            mcpPerUser.put(m.source(), perUser);
            // per-user calls carry the caller's token; the shared login stays with the client (discovery)
            if (perUser) sources.add(new OAuthCredentialResolver.Source(m.source(), login, true, null, null));
        }
        Providers built = providers(providerList, http, mapper);
        logins.putAll(built.logins());
        sources.addAll(built.sources());
        return new OAuthSources(new OAuthCredentialResolver(store, sources), Map.copyOf(logins), Map.copyOf(apis),
                Map.copyOf(mcpPerUser), Map.copyOf(built.logins()), Map.copyOf(built.settings()), http, mapper);
    }

    /** The logins, settings and resolver sources of the providers with {@code userAuth}. */
    private record Providers(Map<String, OAuthLogin> logins, Map<String, ProviderSettings> settings,
                             List<OAuthCredentialResolver.Source> sources) {
    }

    private static Providers providers(List<ProviderSettings> list, HttpClient http, ObjectMapper mapper) {
        Map<String, OAuthLogin> logins = new LinkedHashMap<>();
        Map<String, ProviderSettings> settings = new LinkedHashMap<>();
        List<OAuthCredentialResolver.Source> sources = new ArrayList<>();
        for (ProviderSettings p : list) {
            if (!p.perUser()) continue;
            OAuthLogin login = p.oauth() != null
                    ? new GenericOAuthLogin("Provider '" + p.name() + "'", p.source(), p.oauth(), http, mapper)
                    : new ProviderTokenLogin(p.source(), p.name(), key -> ProviderTokenLogin.header(p.effectiveType(), key));
            logins.put(p.source(), login);
            settings.put(p.source(), p);
            if (login instanceof GenericOAuthLogin g && p.oauth().clientCredentials()) {
                // users may still hold their own credential; the service token is the shared one
                sources.add(new OAuthCredentialResolver.Source(p.source(), login, true, g::clientCredentialsToken,
                        g::header));
            } else {
                sources.add(new OAuthCredentialResolver.Source(p.source(), login, true, null, null));
            }
        }
        return new Providers(logins, settings, sources);
    }

    /**
     * Replaces the {@code provider:<name>} logins and credential sources (a reload of the providers). Stored
     * credentials stay in the token store; the ones of a source that is gone are simply never read.
     */
    public synchronized void reloadProviders(List<ProviderSettings> list) {
        Providers built = providers(list, http, mapper);
        resolver.replaceProviderSources(built.sources());
        Map<String, OAuthLogin> all = new LinkedHashMap<>();
        logins.forEach((k, v) -> {
            if (!k.startsWith("provider:")) all.put(k, v);
        });
        all.putAll(built.logins());
        this.providers = Map.copyOf(built.logins());
        this.providerSettings = Map.copyOf(built.settings());
        this.logins = Map.copyOf(all);
    }

    /**
     * Adds the {@code plugin:<id>:<name>} logins and credential sources of plugins being loaded; the ones there stay.
     */
    public synchronized void addPlugins(List<PluginConnection> connections) {
        if (connections.isEmpty()) return;
        Map<String, OAuthLogin> allLogins = new LinkedHashMap<>(logins);
        Map<String, PluginConnection> allPlugins = new LinkedHashMap<>(plugins);
        List<OAuthCredentialResolver.Source> sources = new ArrayList<>();
        for (PluginConnection c : connections) {
            String label = c.connection().label();
            OAuthLogin login = c.oauth() != null
                    ? new GenericOAuthLogin("Connection '" + label + "' of plugin " + c.pluginId(), c.source(), c.oauth(), http, mapper)
                    : new ProviderTokenLogin(c.source(), label, key -> ProviderTokenLogin.header(null, key));
            allLogins.put(c.source(), login);
            allPlugins.put(c.source(), c);
            sources.add(new OAuthCredentialResolver.Source(c.source(), login, c.connection().perUser(), null, null));
        }
        resolver.addSources(sources);
        this.plugins = Map.copyOf(allPlugins);
        this.logins = Map.copyOf(allLogins);
    }

    /** The connection of a {@code plugin:<id>:<name>} source; null for any other. */
    public PluginConnection plugin(String source) {
        return plugins.get(source);
    }

    /** True for a {@code provider:<name>} source. */
    public boolean isProvider(String source) {
        return providers.containsKey(source);
    }

    /** {@code token} (the user enters an API key) or {@code oauth} for a provider source; null for any other source. */
    public String providerKind(String source) {
        OAuthLogin l = providers.get(source);
        if (l == null) return null;
        return l instanceof ProviderTokenLogin ? "token" : "oauth";
    }

    /**
     * True when a user with no credential of their own is served by the provider's shared credential: the shared
     * OAuth login or service token, else the global key.
     */
    public boolean usesSharedCredential(String source, HarnessPrincipal user) {
        ProviderSettings p = providerSettings.get(source);
        if (p == null || !Boolean.TRUE.equals(p.allowGlobalFallback())) return false;
        if (ProviderSettings.USER_AUTH_OAUTH.equals(p.userAuth())) {
            return resolver.hasShared(source) && (p.oauth() == null || p.oauth().sharedAllowed(user));
        }
        String key = p.toLlmSettings().apiKey();
        return key != null && !key.isBlank();
    }

    /** One of none, connected, expired, failed, service-ok: the state of the shared OAuth credential of a provider. */
    public String sharedState(String source) {
        return providers.containsKey(source) ? resolver.sharedState(source) : "none";
    }

    /** True for a provider whose oauth block is client_credentials: its shared credential is a service token. */
    public boolean sharedServiceAccount(String source) {
        return providers.containsKey(source) && resolver.sharedServiceAccount(source);
    }

    /** The provider name of a {@code provider:<name>} source; null for any other. */
    public String providerName(String source) {
        ProviderSettings p = providerSettings.get(source);
        return p == null ? null : p.name();
    }

    public OAuthCredentialResolver resolver() {
        return resolver;
    }

    /** The logins of the sources, by name ({@code api:<name>}, {@code mcp:<server>}, {@code provider:<name>}, {@code plugin:<id>:<name>}); service accounts excluded. */
    public Map<String, OAuthLogin> logins() {
        return logins;
    }

    /** Whether each user has their own token for the source (else one shared login, by an admin). */
    public boolean perUser(String source) {
        if (providers.containsKey(source)) return true;
        if (plugins.containsKey(source)) return plugins.get(source).connection().perUser();
        if (apis.containsKey(source)) return apis.get(source).perUser() && !apis.get(source).clientCredentials();
        return Boolean.TRUE.equals(mcpPerUser.get(source));
    }

    /** True when a login of the source sends the browser back (authorization code), false for the device flow. */
    public boolean needsRedirect(String source) {
        OAuthLogin p = providers.get(source);
        if (p != null) {
            return p instanceof GenericOAuthLogin g && OAuthSettings.AUTHORIZATION_CODE.equals(g.oauth().effectiveFlow());
        }
        if (plugins.containsKey(source)) return plugins.get(source).needsRedirect();
        RestOAuthLogin l = apis.get(source);
        if (l == null) return mcpPerUser.containsKey(source);
        return OAuthSettings.AUTHORIZATION_CODE.equals(l.api().oauth().effectiveFlow());
    }

    /** True for a REST API that uses a service account (no login). */
    public boolean serviceAccount(String source) {
        RestOAuthLogin l = apis.get(source);
        return l != null && l.clientCredentials();
    }

    /** All OAuth source names, sorted. */
    public List<String> names() {
        List<String> out = new ArrayList<>(apis.keySet());
        out.addAll(mcpPerUser.keySet());
        out.addAll(providers.keySet());
        out.addAll(plugins.keySet());
        out.sort(String::compareTo);
        return out;
    }

    /** Headers to fetch an API's spec with: a client credentials token when {@code oauth.specAuth} asks for it. */
    public Map<String, String> specHeaders(RestApiSettings api) {
        if (api.oauth() == null || !api.oauth().specWithClientCredentials()) return Map.of();
        RestOAuthLogin l = apis.get(api.source());
        return l == null ? Map.of() : l.header(l.clientCredentialsToken());
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
