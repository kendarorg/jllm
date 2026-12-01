package org.kendar.llm.harness.auth;

import java.util.Map;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * The per-user API key of an LLM provider ({@code userAuth: token}), named {@code provider:<name>}. The key the user
 * enters is stored as an {@link OAuthToken} with neither refresh token nor expiry, keyed
 * {@code (userId, provider:<name>)}, so it shares the stores, the encryption at rest and {@code /logout} with the
 * OAuth sources. It is never refreshed.
 */
public final class ProviderTokenLogin implements OAuthLogin {

    private final String provider;
    private final Function<String, Map<String, String>> header;
    private final LongSupplier clock;

    /**
     * @param header turns the key into the request headers of the provider's API
     */
    public ProviderTokenLogin(String provider, Function<String, Map<String, String>> header) {
        this(provider, header, () -> System.currentTimeMillis() / 1000);
    }

    public ProviderTokenLogin(String provider, Function<String, Map<String, String>> header, LongSupplier clock) {
        this.provider = provider;
        this.header = header;
        this.clock = clock;
    }

    /**
     * The request headers of a key: {@code x-api-key} for Anthropic, {@code x-goog-api-key} for Gemini (never the URL),
     * else {@code Authorization: Bearer}.
     */
    public static Map<String, String> header(String providerType, String key) {
        if ("anthropic".equals(providerType)) return Map.of("x-api-key", key);
        if ("gemini".equals(providerType)) return Map.of("x-goog-api-key", key);
        return Map.of("Authorization", "Bearer " + key);
    }

    @Override
    public String name() {
        return "provider:" + provider;
    }

    /** The token record of a key: no refresh token, no expiry. */
    public static OAuthToken token(String key) {
        return new OAuthToken(key, null, 0, Map.of());
    }

    /**
     * Asks the user for the key.
     *
     * @throws OAuthException {@code unsupported} when the front end cannot ask, {@code invalid_request} for a blank key
     */
    @Override
    public OAuthToken login(UserInteraction ui) {
        String key = ui.ask("API key for " + provider + ": ");
        if (key == null) throw new OAuthException("unsupported", name() + ": this front end cannot ask for a key");
        if (key.isBlank()) throw new OAuthException("invalid_request", "No API key given for " + provider);
        return token(key.strip());
    }

    @Override
    public AuthProvider authProvider(TokenStore store, String principalId) {
        return new RefreshingAuthProvider(principalId, name(), store, t -> {
            throw new OAuthException("invalid_grant", name() + " has no refresh token");
        }, t -> header.apply(t.access()), clock);
    }
}
