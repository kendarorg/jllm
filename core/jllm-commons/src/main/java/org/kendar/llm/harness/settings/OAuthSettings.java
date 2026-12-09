package org.kendar.llm.harness.settings;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * OAuth2 of a REST API or of an LLM provider.
 *
 * @param flow             {@code authorization_code} (default, PKCE always), {@code device_code}, or
 *                         {@code client_credentials} (a service account, no login)
 * @param issuer           authorization server; its metadata ({@code /.well-known/oauth-authorization-server},
 *                         then {@code openid-configuration}) gives the endpoints
 * @param authorizationUrl explicit endpoint; wins over the issuer
 * @param tokenUrl         explicit endpoint; wins over the issuer
 * @param deviceAuthorizationUrl explicit device endpoint ({@code device_code}); wins over the issuer
 * @param clientId         required, except with dynamic registration (issuer with a {@code registration_endpoint})
 * @param clientSecret     none = public client; only through {@code ${ENV}}
 * @param scopes           default: the scopes of the spec's oauth2 scheme used by the allowed operations
 * @param extraParams      extra authorization request parameters (e.g. {@code audience})
 * @param perUser          default true ({@code client_credentials}: false): every user logs in with their own
 *                         account; false: one token shared by every user, logged in by an admin
 * @param header           default {@code Authorization}
 * @param scheme           default {@code Bearer}; empty sends the bare token
 * @param specAuth         {@code client_credentials}: the spec is fetched with a client credentials token
 * @param sharedAllow      providers only: who may use the shared credential (the shared login or the service token):
 *                         user ids and {@code role:<name>} entries; null or empty = everyone. A user with their own
 *                         login is never affected
 */
public record OAuthSettings(String flow, String issuer, String authorizationUrl, String tokenUrl,
                    String deviceAuthorizationUrl, String clientId, String clientSecret, List<String> scopes,
                    Map<String, String> extraParams, Boolean perUser, String header, String scheme,
                    String specAuth, List<String> sharedAllow) {

    /** Without a shared-credential allow-list. */
    public OAuthSettings(String flow, String issuer, String authorizationUrl, String tokenUrl,
                         String deviceAuthorizationUrl, String clientId, String clientSecret, List<String> scopes,
                         Map<String, String> extraParams, Boolean perUser, String header, String scheme,
                         String specAuth) {
        this(flow, issuer, authorizationUrl, tokenUrl, deviceAuthorizationUrl, clientId, clientSecret, scopes,
                extraParams, perUser, header, scheme, specAuth, null);
    }

    public static final String AUTHORIZATION_CODE = "authorization_code";
    public static final String DEVICE_CODE = "device_code";
    public static final String CLIENT_CREDENTIALS = "client_credentials";
    private static final Set<String> FLOWS = Set.of(AUTHORIZATION_CODE, DEVICE_CODE, CLIENT_CREDENTIALS);

    public OAuthSettings {
        scopes = scopes == null ? null : List.copyOf(scopes);
        extraParams = extraParams == null ? Map.of() : Map.copyOf(extraParams);
        if (sharedAllow != null) {
            sharedAllow = sharedAllow.stream().filter(e -> e != null && !e.isBlank()).map(String::strip).distinct().toList();
            if (sharedAllow.isEmpty()) sharedAllow = null;
        }
    }

    /** Whether the caller may use the shared credential: no allow-list, or their id or one of their roles is listed. */
    public boolean sharedAllowed(org.kendar.llm.harness.auth.HarnessPrincipal user) {
        if (sharedAllow == null) return true;
        if (user == null) return false;
        for (String e : sharedAllow) {
            if (e.startsWith("role:") ? user.roles().contains(e.substring(5).strip()) : e.equals(user.id())) return true;
        }
        return false;
    }

    public void validate(String label) {
        if (!FLOWS.contains(effectiveFlow())) {
            throw new IllegalArgumentException(label + ": unknown oauth flow '" + flow
                    + "' (authorization_code, device_code or client_credentials)");
        }
        if (CLIENT_CREDENTIALS.equals(effectiveFlow()) && Boolean.TRUE.equals(perUser)) {
            throw new IllegalArgumentException(label
                    + ": oauth flow client_credentials cannot be perUser (there is no user to log in)");
        }
        if (specAuth != null && !specAuth.isBlank() && !CLIENT_CREDENTIALS.equals(specAuth)) {
            throw new IllegalArgumentException(label + ": oauth specAuth can only be client_credentials");
        }
        if (sharedAllow != null && sharedAllow.stream().anyMatch(e -> e.equals("role:"))) {
            throw new IllegalArgumentException(label + ": oauth sharedAllow has an empty role name");
        }
        if (CLIENT_CREDENTIALS.equals(effectiveFlow()) && blank(clientId)) {
            throw new IllegalArgumentException(label + ": oauth client_credentials needs a clientId");
        }
    }

    public String effectiveFlow() {
        return blank(flow) ? AUTHORIZATION_CODE : flow.strip();
    }

    public boolean clientCredentials() {
        return CLIENT_CREDENTIALS.equals(effectiveFlow());
    }

    public boolean effectivePerUser() {
        return perUser != null ? perUser : !clientCredentials();
    }

    public String effectiveHeader() {
        return blank(header) ? "Authorization" : header;
    }

    /** The header value for an access token. */
    public String headerValue(String access) {
        String s = scheme == null ? "Bearer" : scheme.strip();
        return s.isEmpty() ? access : s + " " + access;
    }

    public boolean specWithClientCredentials() {
        return CLIENT_CREDENTIALS.equals(specAuth);
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
