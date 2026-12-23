package org.kendar.llm.harness.llm;

import org.kendar.llm.harness.auth.AuthProvider;
import org.kendar.llm.harness.auth.HarnessPrincipal;
import org.kendar.llm.harness.auth.LoginRequiredException;
import org.kendar.llm.harness.auth.OAuthCredentialResolver;
import org.kendar.llm.harness.auth.ProviderTokenLogin;

import java.util.Map;
import java.util.TreeMap;

/**
 * The credentials of one provider, per call:
 * <pre>
 * userAuth null                          -> the global key
 * the caller has a stored credential     -> it (OAuth refreshed as needed); a 401 refreshes once, never the global key
 * allowGlobalFallback, userAuth oauth     -> the shared OAuth login or service token only, never the global key;
 *                                           a failed shared credential gives
 *                                           {@link org.kendar.llm.harness.auth.SharedCredentialUnavailableException}
 * allowGlobalFallback, userAuth token    -> the global key
 * no caller (no scope)                   -> the global key only, never another user's credential; in a multi-user
 *                                           host ({@link OAuthCredentialResolver#callerRequired}) a
 *                                           {@link LoginRequiredException}, so an unwrapped thread hop fails
 * otherwise                              -> {@link LoginRequiredException}
 * </pre>
 * A 401 of the caller's own credential never moves to the shared one.
 * Header: {@code x-api-key} for Anthropic, {@code Authorization: Bearer} otherwise, plus the {@code headers} of the
 * provider. Credential values are never logged nor put in a message.
 */
public final class ProviderAuth implements AuthSource {

    private final ProviderSettings provider;
    private final LlmSettings connection;
    private final OAuthCredentialResolver credentials;
    private final String source;
    private volatile java.util.function.BiConsumer<String, String> credentialUse = (user, kind) -> { };

    /**
     * Reports, once per call, {@code (userId, kind)}: the caller's id (null without one) and which credential the call
     * carries, {@code user} (the caller's own) or {@code shared} (the shared OAuth login, service token or the
     * provider's global key). Never the credential itself.
     */
    public ProviderAuth onCredential(java.util.function.BiConsumer<String, String> listener) {
        this.credentialUse = listener == null ? (user, kind) -> { } : listener;
        return this;
    }

    /**
     * @param credentials resolves the stored credential of a user; may be empty for a provider with no {@code userAuth}
     * @throws IllegalStateException when the provider has {@code userAuth} and the resolver does not know its source
     */
    public ProviderAuth(ProviderSettings provider, OAuthCredentialResolver credentials) {
        this.provider = provider;
        this.connection = provider.toLlmSettings();
        this.credentials = credentials;
        this.source = provider.source();
        if (provider.perUser() && !credentials.handles(source)) {
            throw new IllegalStateException("Provider '" + provider.name() + "' has userAuth but no credential source '"
                    + source + "' is registered");
        }
    }

    /** True when the provider needs an {@link AuthSource}: per-user credentials or extra headers. */
    public static boolean needed(ProviderSettings p) {
        return p.perUser() || !p.headers().isEmpty();
    }

    public String source() {
        return source;
    }

    private boolean hasGlobalKey() {
        return connection.apiKey() != null && !connection.apiKey().isBlank();
    }

    @Override
    public boolean canAuthenticate(HarnessPrincipal caller) {
        if (!provider.perUser()) return true;
        if (caller != null && credentials.hasCredential(caller, source)) return true;
        if (caller == null) return !credentials.callerRequired() && hasGlobalKey();
        if (!Boolean.TRUE.equals(provider.allowGlobalFallback())) return false;
        return oauthMode() ? sharedOAuth() && sharedAllowed(caller) : hasGlobalKey();
    }

    /** The allow-list of the shared OAuth credential (everyone when none). */
    private boolean sharedAllowed(HarnessPrincipal caller) {
        return provider.oauth() == null || provider.oauth().sharedAllowed(caller);
    }

    private boolean oauthMode() {
        return ProviderSettings.USER_AUTH_OAUTH.equals(provider.userAuth());
    }

    /** The shared OAuth credential (login or service token, or a failed one) is what the fallback uses. */
    private boolean sharedOAuth() {
        return ProviderSettings.USER_AUTH_OAUTH.equals(provider.userAuth()) && credentials.hasShared(source);
    }

    @Override
    public AuthProvider bind(HarnessPrincipal caller) {
        return new Bound(caller);
    }

    private final class Bound implements AuthProvider {
        private final HarnessPrincipal caller;
        /** Decided at the first lookup and kept: a credential stored (or removed) mid-call does not change it. */
        private volatile Boolean user;
        private volatile boolean sharedUsed;
        private final java.util.concurrent.atomic.AtomicBoolean reported = new java.util.concurrent.atomic.AtomicBoolean();

        private void report(String kind) {
            if (reported.compareAndSet(false, true)) credentialUse.accept(caller == null ? null : caller.id(), kind);
        }

        Bound(HarnessPrincipal caller) {
            this.caller = caller;
        }

        private boolean usesUser() {
            Boolean u = user;
            if (u == null) {
                u = provider.perUser() && caller != null && credentials.hasCredential(caller, source);
                user = u;
            }
            return u;
        }

        @Override
        public Map<String, String> headers() {
            Map<String, String> out = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            out.putAll(provider.headers());
            if (usesUser()) {
                out.putAll(credentials.headers(caller, source)); // LoginRequiredException: revoked, never the global key
                report("user");
                return out;
            }
            if (provider.perUser() && caller != null && Boolean.TRUE.equals(provider.allowGlobalFallback())
                    && sharedOAuth()) {
                if (!sharedAllowed(caller)) throw org.kendar.llm.harness.auth.SharedCredentialUnavailableException.notAllowed(source);
                out.putAll(credentials.sharedHeaders(source)); // unavailable: never the global key
                sharedUsed = true;
                report("shared");
                return out;
            }
            boolean globalAllowed = (caller == null && !credentials.callerRequired())
                    || (Boolean.TRUE.equals(provider.allowGlobalFallback()) && !oauthMode());
            if (provider.perUser() && !(globalAllowed && hasGlobalKey())) {
                throw new LoginRequiredException(source);
            }
            if (hasGlobalKey()) {
                out.putAll(ProviderTokenLogin.header(provider.effectiveType(), connection.apiKey()));
                report("shared");
            } else if (connection.requireApiKey()) {
                throw new ModelException("API key for LLM provider '" + provider.name() + "' is not configured");
            }
            return out;
        }

        @Override
        public void onUnauthorized() {
            if (usesUser()) credentials.onUnauthorized(caller, source);
            else if (sharedUsed) credentials.sharedUnauthorized(source);
        }
    }
}
