package org.kendar.llm.harness.auth;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * The OAuth headers of the REST APIs and MCP servers that declare OAuth, per call and per caller:
 * <pre>
 * headers(principal, "api:crm"):
 *   no oauth for this source            -> {}
 *   client_credentials (no users)       -> cached service token (memory, renewed 60 s before expiry)
 *   perUser ? principal.id : null       -> key
 *   no stored token for (key, source)   -> LoginRequiredException
 *   else                                -> the token's header, refreshed as needed
 * </pre>
 * Provider sources also have a shared credential ({@link #sharedHeaders}): the login stored at key null, or the
 * service token of a client_credentials source. Its failures are remembered ({@link #sharedState}).
 * One {@link RefreshingAuthProvider} per {@code (key, source)}, in a bounded cache; {@link #forget} drops it (logout).
 * Joined after the embedder's resolver with {@link CredentialResolver#chain}, so its header wins.
 */
public final class OAuthCredentialResolver implements CredentialResolver {

    private static final int MAX_PROVIDERS = 1000;
    private static final long SKEW_SECONDS = 60;

    /**
     * One OAuth source.
     *
     * @param login             builds the refreshing provider of a key
     * @param perUser           every principal has their own token; with {@code clientCredentials} set it means a
     *                          provider source: users keep their own logins and the service token is the shared credential
     * @param clientCredentials fetches a service token; null when the source uses stored logins
     * @param header            the header of a service token
     */
    public record Source(String name, OAuthLogin login, boolean perUser, Supplier<OAuthToken> clientCredentials,
                         Function<OAuthToken, Map<String, String>> header) {
    }

    private record Key(String principal, String source) {
    }

    private final TokenStore store;
    private volatile Map<String, Source> sources;
    private final LongSupplier clock;
    private final Map<Key, AuthProvider> providers = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Key, AuthProvider> eldest) {
            return size() > MAX_PROVIDERS;
        }
    };
    private final Map<String, OAuthToken> serviceTokens = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, Boolean> sharedFailures = new java.util.concurrent.ConcurrentHashMap<>();

    public OAuthCredentialResolver(TokenStore store, Iterable<Source> sources) {
        this(store, sources, () -> System.currentTimeMillis() / 1000);
    }

    public OAuthCredentialResolver(TokenStore store, Iterable<Source> sources, LongSupplier clock) {
        this.store = store;
        this.clock = clock;
        Map<String, Source> m = new LinkedHashMap<>();
        for (Source s : sources) m.put(s.name(), s);
        this.sources = Map.copyOf(m);
    }

    /**
     * Replaces the {@code provider:<name>} sources (a reload of the providers) and drops what is cached for the old
     * ones; the other sources stay.
     */
    public synchronized void replaceProviderSources(Iterable<Source> next) {
        Map<String, Source> m = new LinkedHashMap<>();
        sources.forEach((k, v) -> {
            if (!k.startsWith("provider:")) m.put(k, v);
        });
        for (Source s : next) m.put(s.name(), s);
        this.sources = Map.copyOf(m);
        synchronized (providers) {
            providers.keySet().removeIf(k -> k.source().startsWith("provider:"));
        }
    }

    /** Adds sources; one with the name of a source that is there replaces it. */
    public synchronized void addSources(Iterable<Source> more) {
        Map<String, Source> m = new LinkedHashMap<>(sources);
        for (Source s : more) m.put(s.name(), s);
        this.sources = Map.copyOf(m);
    }

    public boolean isEmpty() {
        return sources.isEmpty();
    }

    /** Whether the source is handled here. */
    public boolean handles(String source) {
        return sources.containsKey(source);
    }

    /** Whether each user logs in to the source on their own (false: one shared login, or a service account). */
    public boolean perUser(String source) {
        Source s = sources.get(source);
        return s != null && s.perUser();
    }

    /** Whether the source has no login at all, only a service token (REST API with client_credentials). */
    public boolean serviceAccount(String source) {
        Source s = sources.get(source);
        return s != null && s.clientCredentials() != null && !s.perUser();
    }

    /** Whether the source is a per-user source that also has a service token as its shared credential. */
    public boolean sharedServiceAccount(String source) {
        Source s = sources.get(source);
        return s != null && s.clientCredentials() != null && s.perUser();
    }

    /**
     * Whether a shared credential is configured for the source: a stored login at the shared key, a service token
     * source, or a recorded failure of the shared credential (so a failed one is never replaced by another credential).
     */
    public boolean hasShared(String source) {
        Source s = sources.get(source);
        if (s == null) return false;
        if (s.clientCredentials() != null || sharedFailures.containsKey(source)) return true;
        return store != null && store.get(null, source).isPresent();
    }

    /** One of none, connected, expired, failed, service-ok. */
    public String sharedState(String source) {
        Source s = sources.get(source);
        if (s == null) return "none";
        if (sharedFailures.containsKey(source)) return "failed";
        if (s.clientCredentials() != null) return "service-ok";
        OAuthToken t = store == null ? null : store.get(null, source).orElse(null);
        if (t == null) return "none";
        return t.refresh() == null && t.expiresWithin(clock.getAsLong(), 0) ? "expired" : "connected";
    }

    /**
     * The headers of the shared credential of a provider source, refreshed as needed.
     *
     * @throws SharedCredentialUnavailableException when it cannot be used; the failure is remembered
     */
    public Map<String, String> sharedHeaders(String source) {
        Source s = sources.get(source);
        if (s == null) throw new SharedCredentialUnavailableException(source, null);
        try {
            Map<String, String> h = s.clientCredentials() != null
                    ? s.header().apply(serviceToken(s))
                    : provider(new Key(null, source), s).headers();
            sharedFailures.remove(source);
            return h;
        } catch (RuntimeException e) { // boundary: any failure of the shared credential, never the global key
            sharedFailures.put(source, Boolean.TRUE);
            throw new SharedCredentialUnavailableException(source, e);
        }
    }

    /** A 401 with the shared credential: the next lookup refreshes (login) or fetches again (service token). */
    public void sharedUnauthorized(String source) {
        Source s = sources.get(source);
        if (s == null) return;
        if (s.clientCredentials() != null) serviceTokens.remove(source);
        else provider(new Key(null, source), s).onUnauthorized();
    }

    /** Whether the caller has a stored credential for the source (no refresh, no network). */
    public boolean hasCredential(HarnessPrincipal user, String source) {
        return handles(source) && store.get(keyOf(user, source), source).isPresent();
    }

    private volatile boolean callerRequired;

    /**
     * A multi-user host sets this: a call of a per-user provider with no caller (an unwrapped thread hop) is refused
     * with {@link LoginRequiredException} instead of silently using the provider's global key.
     */
    public OAuthCredentialResolver callerRequired(boolean required) {
        this.callerRequired = required;
        return this;
    }

    public boolean callerRequired() {
        return callerRequired;
    }

    /** A resolver that knows no source. */
    public static OAuthCredentialResolver none() {
        return new OAuthCredentialResolver(null, java.util.List.of());
    }

    /** The store key of a caller for a source: their id when the source is per user, else null. */
    public String keyOf(HarnessPrincipal user, String source) {
        return perUser(source) && user != null ? user.id() : null;
    }

    @Override
    public Map<String, String> headers(HarnessPrincipal user, String source) {
        Source s = sources.get(source);
        if (s == null) return Map.of();
        if (s.clientCredentials() != null && !s.perUser()) return s.header().apply(serviceToken(s));
        return provider(new Key(keyOf(user, source), source), s).headers();
    }

    @Override
    public boolean onUnauthorized(HarnessPrincipal user, String source) {
        Source s = sources.get(source);
        if (s == null) return false;
        if (s.clientCredentials() != null && !s.perUser()) {
            serviceTokens.remove(source);
            return true;
        }
        provider(new Key(keyOf(user, source), source), s).onUnauthorized();
        return true;
    }

    /** Drops what is cached for a principal's source (logout, new login); null is the shared login, and clears its failure. */
    public void forget(String principalId, String source) {
        if (principalId == null) sharedFailures.remove(source);
        synchronized (providers) {
            providers.remove(new Key(principalId, source));
        }
    }

    /** Drops everything cached for a principal (user deleted). */
    public void forgetAll(String principalId) {
        synchronized (providers) {
            providers.keySet().removeIf(k -> Objects.equals(k.principal(), principalId));
        }
    }

    private AuthProvider provider(Key key, Source s) {
        synchronized (providers) {
            return providers.computeIfAbsent(key, k -> s.login().authProvider(store, k.principal()));
        }
    }

    /** The cached service token, renewed (single flight per source) when it is about to expire. */
    private OAuthToken serviceToken(Source s) {
        OAuthToken t = serviceTokens.get(s.name());
        if (t != null && !t.expiresWithin(clock.getAsLong(), SKEW_SECONDS)) return t;
        synchronized (s) {
            t = serviceTokens.get(s.name());
            if (t != null && !t.expiresWithin(clock.getAsLong(), SKEW_SECONDS)) return t;
            try {
                t = s.clientCredentials().get();
            } catch (OAuthException e) {
                throw new IllegalStateException("Service login of " + s.name() + " failed: " + e.getMessage(), e);
            }
            serviceTokens.put(s.name(), t);
            return t;
        }
    }
}
