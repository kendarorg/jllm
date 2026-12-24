package org.kendar.llm.harness.llm;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.kendar.llm.harness.auth.HarnessPrincipal;
import org.kendar.llm.harness.auth.OAuthCredentialResolver;

import java.util.*;
import java.util.function.Predicate;

/**
 * The providers of a harness: those of the settings list, the implicit built-ins ({@code anthropic}, {@code openai}, {@code openaiGpt62},
 * {@code qwen}, {@code llamacpp}, {@code ollama}, {@code litellm}, {@code fake}) and one {@code custom} entry that lives for the session only.
 */
public final class ProviderCatalog {

    public static final String CUSTOM = "custom (session)";
    private static final Set<String> BUILT_INS = Set.of("anthropic", "openai", ProviderNames.OPENAI_RESPONSES, "gemini", "grok", "qwen", "llamacpp", "ollama", ProviderNames.LITELLM, ProviderNames.FAKE);

    private volatile Map<String, ProviderSettings> configured = Map.of();
    private volatile ProviderSettings custom;
    private final ObjectMapper mapper;
    private final int defaultMaxTokens;
    private final OAuthCredentialResolver credentials;
    private volatile CredentialListener credentialUse = (user, provider, kind) -> { };

    /** Receives which credential a model call carried. */
    @FunctionalInterface
    public interface CredentialListener {
        void used(String user, String provider, String kind);
    }

    /**
     * Receives {@code (userId, provider, kind)} once per model call of a provider with per-user authentication: the
     * caller's id (null without one), and {@code user} when the call carried the caller's own credential,
     * {@code shared} for the shared credential or the global key. The metrics hook.
     */
    public void onCredentialUse(CredentialListener listener) {
        this.credentialUse = listener == null ? (user, provider, kind) -> { } : listener;
    }

    /**
     * @param credentials resolves the credential of a user for the providers with {@code userAuth}
     *                    ({@code provider:<name>} sources); {@link OAuthCredentialResolver#none()} when no provider has one
     * @throws IllegalArgumentException for a duplicate or unnamed provider, or when two providers are marked
     *                                  {@code fast}
     */
    public ProviderCatalog(List<ProviderSettings> providers, ObjectMapper mapper, int defaultMaxTokens,
                           OAuthCredentialResolver credentials) {
        this.configured = index(providers);
        this.mapper = mapper;
        this.defaultMaxTokens = defaultMaxTokens;
        this.credentials = credentials;
    }

    private static Map<String, ProviderSettings> index(List<ProviderSettings> providers) {
        Map<String, ProviderSettings> out = new LinkedHashMap<>();
        ProviderSettings fast = null;
        for (ProviderSettings p : providers) {
            if (p.name() == null || p.name().isBlank()) throw new IllegalArgumentException("A provider has no name");
            if (out.putIfAbsent(p.name(), p) != null) {
                throw new IllegalArgumentException("Duplicate provider '" + p.name() + "'");
            }
            if (p.isFast()) {
                if (fast != null) {
                    throw new IllegalArgumentException("Providers '" + fast.name() + "' and '" + p.name()
                            + "' are both marked fast: only one provider can serve the helper calls");
                }
                fast = p;
            }
        }
        return out;
    }

    /**
     * Replaces the configured providers (a reload). Clients already built keep working with what they were built
     * from; ask {@link #client} again for the new definition.
     *
     * @throws IllegalArgumentException for the reasons of the constructor; nothing changes then
     */
    public void replace(List<ProviderSettings> providers) {
        this.configured = index(providers);
    }

    /** The provider marked {@code fast}, or null when none is. */
    public ProviderSettings fastProvider() {
        return configured.values().stream().filter(ProviderSettings::isFast).findFirst().orElse(null);
    }

    /** Names offered in a menu: the configured providers, then the session entry if one exists. */
    public List<String> names() {
        List<String> out = new ArrayList<>(configured.keySet());
        if (custom != null) out.add(CUSTOM);
        return out;
    }

    /** Whether {@code name} is an implicit built-in provider (usable without being configured). */
    public static boolean isBuiltIn(String name) {
        return name != null && BUILT_INS.contains(name.trim().toLowerCase(Locale.ROOT));
    }

    /** The provider by name: configured, the session entry, or an implicit built-in; null if unknown. */
    public ProviderSettings find(String name) {
        if (name == null) return null;
        ProviderSettings p = configured.get(name);
        if (p != null) return p;
        if (CUSTOM.equals(name)) return custom;
        String key = name.trim().toLowerCase(Locale.ROOT);
        if (BUILT_INS.contains(key)) {
            return new ProviderSettings(key, key, null, null, null, defaultMaxTokens, null, null, null, null, null, null,
                    null, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
        }
        return null;
    }

    /** Sets the session-only entry (never written to a settings file) and returns its name. */
    public String setCustom(ProviderSettings settings) {
        custom = new ProviderSettings(CUSTOM, settings.type(), settings.baseUrl(), settings.apiKey(),
                settings.model(), settings.maxTokens() != null ? settings.maxTokens() : defaultMaxTokens,
                settings.maxRetries(), settings.timeoutSeconds(), settings.streamIdleSeconds(), settings.requireApiKey(),
                settings.useMaxCompletionTokens(), settings.contextTokens(), settings.smallModel(),
                settings.temperature(), settings.order(), settings.thinking(), settings.stream(),
                null, null, null, settings.headers(), null, settings.grounding(), settings.pricing(), settings.latencyMs(), null, settings.cacheControl()); // a session override never keeps a user's login
        return CUSTOM;
    }

    /** @throws IllegalArgumentException for an unknown name */
    public ModelClient client(String name) {
        ProviderSettings p = find(name);
        if (p == null) {
            throw new IllegalArgumentException("Unknown provider '" + name + "' (known: "
                    + String.join(", ", names()) + "; built-in: " + String.join(", ", BUILT_INS) + ")");
        }
        return client(p);
    }

    /** The client of the provider, falling back to the providers with a higher {@code order} when it fails. */
    public ModelClient client(ProviderSettings p) {
        ModelClient primary = single(p);
        List<ProviderSettings> next = new ArrayList<>();
        for (ProviderSettings c : configured.values()) {
            if (c.order() != null && !c.name().equals(p.name()) && (p.order() == null || c.order() > p.order())) {
                next.add(c);
            }
        }
        if (next.isEmpty()) return primary;
        next.sort(java.util.Comparator.comparingInt(ProviderSettings::order));
        List<FallbackModelClient.Candidate> chain = new ArrayList<>();
        chain.add(new FallbackModelClient.Candidate(p.name(), () -> primary, authenticates(p)));
        for (ProviderSettings n : next) {
            chain.add(new FallbackModelClient.Candidate(n.name(), () -> single(n), authenticates(n)));
        }
        return new FallbackModelClient(chain);
    }

    /** What a user would call a provider with: the global key, their own credential, the shared key, or nothing. */
    public enum UserState {
        /** The provider has no per-user authentication: the global key serves everyone. */
        GLOBAL_KEY,
        /** The user has a credential of their own. */
        CONNECTED,
        /** The user has none and {@code allowGlobalFallback} lets the global key serve them. */
        SHARED_KEY,
        /** The user has none and a call would ask them to connect. */
        NOT_CONNECTED
    }

    /** The state of {@code caller} (null: no user) for the provider. Never reads the credential itself. */
    public UserState stateOf(ProviderSettings p, HarnessPrincipal caller) {
        if (!p.perUser()) return UserState.GLOBAL_KEY;
        if (caller != null && credentials.hasCredential(caller, p.source())) return UserState.CONNECTED;
        return new ProviderAuth(p, credentials).canAuthenticate(caller) ? UserState.SHARED_KEY : UserState.NOT_CONNECTED;
    }

    /** Whether the user of the call has a credential for the provider (the chain skips it otherwise). */
    private Predicate<HarnessPrincipal> authenticates(ProviderSettings p) {
        if (!p.perUser()) return caller -> true;
        ProviderAuth auth = new ProviderAuth(p, credentials);
        return auth::canAuthenticate;
    }

    private ModelClient single(ProviderSettings p) {
        ModelClient c = ModelClients.from(p.toLlmSettings(), mapper);
        if (ProviderAuth.needed(p)) {
            AuthSource auth = new ProviderAuth(p, credentials)
                    .onCredential((user, kind) -> {
                        OwnKeyCall.credential(kind);
                        credentialUse.used(user, p.name(), kind);
                    });
            if (c instanceof ConfigurableModelClient m) m.authSource(auth);
        }
        if (!p.streams()) {
            if (c instanceof ConfigurableModelClient m) m.streaming(false);
        }
        // Anthropic never receives a temperature: Claude 5 models and the current API version reject it
        // nor GPT-6.2 (Responses rejects it)
        if (p.temperature() != null && !p.effectiveType().equals("anthropic")
                && !p.effectiveType().equals(ProviderNames.OPENAI_RESPONSES)) {
            c = new TemperatureModelClient(c, p.temperature());
        }
        if (p.thinking() != null) c = new ThinkingModelClient(c, p.thinking());
        return new PricingModelClient(c, p.pricing());
    }
}
