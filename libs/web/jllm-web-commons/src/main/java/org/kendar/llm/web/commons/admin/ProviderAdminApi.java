package org.kendar.llm.web.commons.admin;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.auth.OAuthCredentialResolver;
import org.kendar.llm.harness.identity.User;
import org.kendar.llm.harness.identity.UserRepository;
import org.kendar.llm.harness.llm.ProviderCatalog;
import org.kendar.llm.harness.llm.ProviderSettings;
import org.kendar.llm.harness.safety.ContentWarnings;
import org.kendar.llm.harness.settings.FolderTrust;
import org.kendar.llm.harness.settings.HarnessSettingsLoader;
import org.kendar.llm.harness.settings.SettingsSink;
import org.kendar.llm.harness.settings.VirtualConfigProvider;
import org.kendar.llm.web.commons.ApiException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Administration of the LLM providers and their authentication ({@code /api/admin/providers}): the {@code providers}
 * list and the {@code defaultProvider} of the settings, and the state of each user's credential. Only admins get here.
 * <p>
 * A change is saved to the settings sink ({@link StoredProviders}; the whole {@code providers} section, which on the
 * first write also takes over what an older deployment kept in the global settings document) and applied to the running harness
 * ({@link AgentHarness#reloadProviders}): runs in progress keep their client, the next run uses the new definition.
 * What cannot be applied live is returned as {@code notices} ({@code restartRequired} is then true). Secrets are never
 * shown and never accepted as literals: {@code apiKey} and {@code oauth.clientSecret} are {@code ${ENV_VAR}}
 * references; a credential of a user is only ever reported as present or absent.
 * <p>
 * Several nodes: a change holds the cluster lease {@value #WRITE_LEASE} and starts from a fresh read of the store, so
 * two administrators on two nodes never overwrite each other's change; every other node applies the stored providers
 * to its own harness when its settings sink reloads ({@code ClusterSettings}).
 */
public class ProviderAdminApi {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    private static final Pattern ENV_ONLY = Pattern.compile("\\$\\{[A-Za-z_][A-Za-z0-9_]*}");
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}");
    /** The fields the admin screen edits; any other key of a stored provider is kept as it is. */
    private static final Set<String> EDITABLE = Set.of("type", "baseUrl", "apiKey", "model", "maxTokens",
            "contextTokens", "order", "fast", "stream", "smallModel", "temperature", "userAuth", "oauth",
            "allowGlobalFallback", "grounding", "headers", "pricing", "latencyMs", "provisioned");
    /** The LiteLLM keys of a model price, in USD per token. */
    private static final Set<String> PRICING_KEYS = Set.of("input_cost_per_token", "output_cost_per_token",
            "cache_read_input_token_cost", "cache_creation_input_token_cost", "output_cost_per_reasoning_token");

    private final VirtualConfigProvider config;
    private final StoredProviders store;
    private final Object lock = new Object();
    private final AgentHarness harness;
    private final UserRepository users;
    private final SettingsSink sink;
    private final org.kendar.llm.cluster.Cluster cluster;
    /** The cluster lease of a change of the providers. */
    static final String WRITE_LEASE = "settings:providers";
    private static final java.time.Duration WRITE_WAIT = java.time.Duration.ofSeconds(10);
    private static final ThreadLocal<Boolean> WRITING = ThreadLocal.withInitial(() -> false);
    /** The stored providers and default provider last applied to the harness (JSON), to apply only a change. */
    private volatile String applied;

    /**
     * The environment variables an admin may reference are those {@code config.envAllow()} lists.
     *
     * @param cluster serializes the changes of every node
     */
    public ProviderAdminApi(VirtualConfigProvider config, SettingsSink sink, AgentHarness harness, UserRepository users,
                            org.kendar.llm.cluster.Cluster cluster) {
        this.config = config;
        this.store = new StoredProviders(config, sink);
        this.harness = harness;
        this.users = users;
        this.sink = sink;
        this.cluster = cluster;
        this.applied = storedState();
        sink.onChange(sections -> applyStored());
    }

    private String storedState() {
        return String.valueOf(sink.get(StoredProviders.PROVIDERS).orElse(null)) + "|"
                + sink.get(StoredProviders.DEFAULT_PROVIDER).orElse(null);
    }

    /**
     * Another node changed the providers: applies the stored ones to this harness. Nothing when they did not change or
     * this node is the writer (it applies its own change).
     */
    private void applyStored() {
        if (WRITING.get()) return;
        String now = storedState();
        if (now.equals(applied)) return;
        applied = now;
        try {
            var notices = harness.reloadProviders(effective(store.providers(), store.defaultProvider()), store.defaultProvider())
                    .notices();
            if (!notices.isEmpty()) {
                org.slf4j.LoggerFactory.getLogger(ProviderAdminApi.class)
                        .warn("Providers changed on another node; not applied live here: {}", notices);
            }
        } catch (RuntimeException e) { // boundary: a listener; the stored list was valid where it was written
            org.slf4j.LoggerFactory.getLogger(ProviderAdminApi.class)
                    .warn("Providers changed on another node and not applied here: {}", e.toString());
        }
    }

    /** Runs a change under the local lock and the cluster lease, on a fresh read of the store. */
    private <T> T write(java.util.function.Supplier<T> change) {
        synchronized (lock) {
            try {
                long end = System.nanoTime() + WRITE_WAIT.toNanos();
                while (!cluster.locks().acquire(WRITE_LEASE, cluster.nodeId(), WRITE_WAIT.multipliedBy(3))) {
                    if (System.nanoTime() > end) throw new ApiException(409, "The providers are being changed on another node; try again");
                    lock.wait(100); // the lease is not held yet: other threads of this node may go on
                }
            } catch (org.kendar.llm.cluster.ClusterUnavailableException e) {
                throw new ApiException(503, "The providers cannot be changed now: the cluster backend is unavailable");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ApiException(503, "Interrupted");
            }
            try {
                sink.reload(); // another node's last change, applied here too
                WRITING.set(true);
                T out = change.get();
                applied = storedState();
                return out;
            } finally {
                WRITING.remove();
                try {
                    cluster.locks().release(WRITE_LEASE, cluster.nodeId());
                } catch (org.kendar.llm.cluster.ClusterUnavailableException e) {
                    // the lease expires by itself
                }
            }
        }
    }

    // ---- read

    /** The providers of the settings document with the state of their per-user credentials. Never a secret. */
    public List<Map<String, Object>> list() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (JsonNode p : store.providers()) out.add(view(p));
        return out;
    }

    private Map<String, Object> view(JsonNode p) {
        Map<String, Object> m = new LinkedHashMap<>();
        String name = p.path("name").asText();
        m.put("name", name);
        for (String k : List.of("type", "baseUrl", "model", "maxTokens", "contextTokens", "order", "fast", "stream",
                "smallModel", "temperature", "userAuth", "allowGlobalFallback", "grounding", "latencyMs", "provisioned")) {
            if (p.hasNonNull(k)) m.put(k, MAPPER.convertValue(p.get(k), Object.class));
        }
        if (p.hasNonNull("pricing")) m.put("pricing", MAPPER.convertValue(p.get("pricing"), Object.class));
        if (p.has("headers")) {
            Map<String, Object> headers = new LinkedHashMap<>();
            p.get("headers").fields().forEachRemaining(e -> headers.put(e.getKey(),
                    secretHeader(e.getKey()) && !ENV_ONLY.matcher(e.getValue().asText()).matches()
                            ? "***" : MAPPER.convertValue(e.getValue(), Object.class)));
            m.put("headers", headers);
        }
        JsonNode key = p.get("apiKey");
        m.put("apiKey", key != null && key.isTextual() && ENV_ONLY.matcher(key.asText()).matches() ? key.asText() : null);
        m.put("apiKeySet", key != null && !key.isNull() && !key.asText().isBlank());
        JsonNode o = p.get("oauth");
        if (o != null && o.isObject()) {
            ObjectNode view = ((ObjectNode) o.deepCopy());
            JsonNode secret = view.remove("clientSecret");
            m.put("oauth", MAPPER.convertValue(view, Object.class));
            m.put("clientSecret", secret != null && ENV_ONLY.matcher(secret.asText()).matches() ? secret.asText() : null);
        }
        String source = "provider:" + name;
        m.put("connectedUsers", connected(source).size());
        if ("oauth".equals(p.path("userAuth").asText(null))) {
            m.put("sharedState", harness.auth().oauth().sharedState(source));
            m.put("sharedServiceAccount", harness.auth().oauth().sharedServiceAccount(source));
        }
        return m;
    }

    private List<String> connected(String source) {
        List<String> ids = new ArrayList<>();
        for (User u : users.all()) {
            if (harness.auth().tokenStore().get(u.id(), source).isPresent()) ids.add(u.id());
        }
        return ids;
    }

    /** {@code GET /api/admin/providers/{name}/users}: who has a credential for the provider (state only). */
    public List<Map<String, Object>> users(String name) {
        stored(name);
        String source = "provider:" + name;
        List<Map<String, Object>> out = new ArrayList<>();
        for (User u : users.all()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", u.id());
            m.put("name", u.name());
            m.put("connected", harness.auth().tokenStore().get(u.id(), source).isPresent());
            out.add(m);
        }
        return out;
    }

    // ---- write

    /**
     * {@code PUT /api/admin/providers/{name}}: creates or updates a provider of the settings document. Absent fields
     * keep their stored value, {@code null} removes one. When the authentication mode changes, the credentials users
     * stored for the old mode are orphaned: they are listed as {@code orphanedCredentials} and removed when
     * {@code forgetAll} is true.
     */
    public Map<String, Object> put(String name, Map<String, Object> body, boolean forgetAll) {
        return write(() -> doPut(name, body, forgetAll));
    }

    private Map<String, Object> doPut(String name, Map<String, Object> body, boolean forgetAll) {
        if (name == null || !NAME.matcher(name).matches()) {
            throw new ApiException(400, "Provider name: 1-64 of letters, digits, '_', '.' and '-'");
        }
        if (body == null) throw new ApiException(400, "No provider given");
        for (String k : body.keySet()) {
            if (!EDITABLE.contains(k)) throw new ApiException(400, "Unknown provider field '" + k + "'");
        }
        refuseBadPricing(body.get("pricing"));
        ArrayNode list = store.providers();
        ObjectNode existing = null;
        int at = -1;
        for (int i = 0; i < list.size(); i++) {
            if (name.equals(list.get(i).path("name").asText())) {
                existing = (ObjectNode) list.get(i).deepCopy();
                at = i;
            }
        }
        String oldMode = existing == null ? null : existing.path("userAuth").asText(null);
        final ObjectNode node = existing != null ? existing : JsonNodeFactory.instance.objectNode().put("name", name);
        body.forEach((k, v) -> {
            if (v == null) node.remove(k);
            else node.set(k, MAPPER.valueToTree(v));
        });
        refuseLiteralSecrets(node);
        refuseUnlistedEnvironment(node);
        if (at < 0) list.add(node);
        else list.set(at, node);
        validate(list);
        String newMode = node.path("userAuth").asText(null);
        boolean modeChanged = !java.util.Objects.equals(blankToNull(oldMode), blankToNull(newMode));
        int orphaned = 0;
        if (modeChanged && at >= 0) {
            String source = "provider:" + name;
            List<String> ids = connected(source);
            orphaned = ids.size();
            if (forgetAll) ids.forEach(id -> harness.auth().tokenStore().remove(id, source));
        }
        List<ProviderSettings> effective = effective(list, store.defaultProvider());
        save(list);
        Map<String, Object> out = view(node);
        List<String> notices = reload(effective, store.defaultProvider());
        out.put("notices", notices);
        out.put("restartRequired", !notices.isEmpty());
        out.put("orphanedCredentials", forgetAll ? 0 : orphaned);
        out.put("forgotten", forgetAll ? orphaned : 0);
        return out;
    }

    /**
     * {@code DELETE /api/admin/providers/{name}}: removes it from the stored providers and applies the list to the
     * running server. Removing the default provider also clears the default (a default that names no provider would
     * stop the next start).
     */
    public void delete(String name, boolean forgetAll) {
        write(() -> {
            doDelete(name, forgetAll);
            return null;
        });
    }

    private void doDelete(String name, boolean forgetAll) {
        stored(name);
        ArrayNode list = store.providers();
        for (int i = list.size() - 1; i >= 0; i--) {
            if (name.equals(list.get(i).path("name").asText())) list.remove(i);
        }
        validate(list);
        String defaultProvider = name.equals(store.defaultProvider()) ? null : store.defaultProvider();
        List<ProviderSettings> effective = effective(list, defaultProvider);
        if (forgetAll) {
            String source = "provider:" + name;
            connected(source).forEach(id -> harness.auth().tokenStore().remove(id, source));
        }
        if (defaultProvider == null && store.defaultProvider() != null) store.putDefaultProvider(null);
        save(list);
        reload(effective, defaultProvider);
    }

    /** {@code DELETE /api/admin/providers/{name}/users/{id}}: removes the credential of one user (live). */
    public void revoke(String name, String userId) {
        stored(name);
        String source = "provider:" + name;
        if (harness.auth().oauth().isProvider(source)) harness.auth().logout(userId, source);
        else harness.auth().tokenStore().remove(userId, source);
    }

    /**
     * {@code DELETE /api/admin/providers/{name}/shared}: disconnects the shared login (the one users without their own
     * credential use when {@code allowGlobalFallback} is on). 404 when the provider does not log users in with OAuth.
     */
    public void disconnectShared(String name) {
        JsonNode p = stored(name);
        String source = "provider:" + name;
        if (!"oauth".equals(p.path("userAuth").asText(null)) || !harness.auth().oauth().isProvider(source)) {
            throw new ApiException(404, name + " has no shared OAuth login");
        }
        harness.auth().logout(null, source);
    }

    /**
     * {@code POST /api/admin/providers/{name}/test}: one tiny completion with the provider as it is now, to see that
     * the address, the key and the model work. Always answers 200 with {@code ok}; on failure {@code error} says why,
     * with every configured secret removed. A provider with per-user credentials and no shared key has nothing to
     * test with: that is reported as a failure, not tried.
     */
    public Map<String, Object> test(String name) {
        stored(name);
        ProviderSettings p = harness.providers().find(name);
        if (p == null) throw new ApiException(404, "Unknown provider " + name);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", name);
        if (p.perUser() && !Boolean.TRUE.equals(p.allowGlobalFallback())) {
            out.put("ok", false);
            out.put("error", "Users sign in with their own credential and no shared key is allowed: nothing to test with");
            return out;
        }
        long start = System.nanoTime();
        try {
            var client = org.kendar.llm.harness.llm.ModelClients.from(p.toLlmSettings(), MAPPER);
            client.simpleComplete("provider-test", "Answer with one word.", "ping", 16);
            out.put("ok", true);
        } catch (RuntimeException e) { // boundary: any failure of the call is the answer of the test
            out.put("ok", false);
            if (!(e instanceof org.kendar.llm.harness.error.HarnessFailure))
                org.slf4j.LoggerFactory.getLogger(ProviderAdminApi.class).warn("Test call to provider {} failed", name, e);
            out.put("error", redact(e, p));
        }
        out.put("latencyMs", (System.nanoTime() - start) / 1_000_000);
        return out;
    }

    private static final Pattern TOKEN_LIKE = Pattern.compile("(?i)(bearer\\s+|sk-|key[=:]\\s*)[A-Za-z0-9._~+/=-]{8,}");

    /** The message of the failure without the key, the header values or anything that looks like a token. */
    private static String redact(Throwable e, ProviderSettings p) {
        // only a deliberate failure shows its message; anything else shows its type (it was logged by the caller)
        String m = e.getClass().getSimpleName()
                + (!(e instanceof org.kendar.llm.harness.error.HarnessFailure) || e.getMessage() == null ? "" : ": " + e.getMessage());
        List<String> secrets = new ArrayList<>();
        secrets.add(p.apiKey());
        if (p.headers() != null) secrets.addAll(p.headers().values());
        for (String s : secrets) {
            if (s != null && s.length() >= 4) m = m.replace(s, "***");
        }
        m = TOKEN_LIKE.matcher(m).replaceAll("$1***");
        return m.length() > 500 ? m.substring(0, 500) + "..." : m;
    }

    /** {@code GET /api/admin/providers/_default}: the stored default provider, or null. */
    public Map<String, Object> defaultProvider() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("defaultProvider", store.defaultProvider());
        return out;
    }

    /**
     * {@code PUT /api/admin/providers/_default}: sets (or, with null, clears) the default provider and applies it to
     * the running server: when the active model is the old default (or there is none), the new default becomes active
     * for the next run. A model set with {@code jllm.provider} differs from the default and stays.
     */
    public Map<String, Object> setDefaultProvider(String name) {
        return write(() -> {
            String value = name == null || name.isBlank() ? null : name;
            ArrayNode list = store.providers();
            if (value != null && harness.providers().find(value) == null && list.findValuesAsText("name").stream()
                    .noneMatch(value::equals)) {
                throw new ApiException(404, "Unknown provider " + value);
            }
            List<ProviderSettings> effective = effective(list, value);
            try {
                store.putDefaultProvider(value);
            } catch (IllegalArgumentException e) {
                throw new ApiException(400, e.getMessage());
            }
            List<String> notices = reload(effective, value);
            Map<String, Object> out = defaultProvider();
            out.put("restartRequired", !notices.isEmpty());
            out.put("notices", notices);
            return out;
        });
    }

    /**
     * {@code PUT /api/admin/providers/_order}: the fallback chain, in order. The listed providers get the order 1, 2,
     * ... and the others none (never a fallback). An empty list clears every order.
     */
    public Map<String, Object> setOrder(List<String> names) {
        return write(() -> doSetOrder(names));
    }

    private Map<String, Object> doSetOrder(List<String> names) {
        if (names == null) throw new ApiException(400, "No order given");
        if (new java.util.HashSet<>(names).size() != names.size()) throw new ApiException(400, "A provider is listed twice");
        for (String n : names) stored(n);
        ArrayNode list = store.providers();
        for (JsonNode n : list) {
            ObjectNode o = (ObjectNode) n;
            int at = names.indexOf(o.path("name").asText());
            if (at < 0) o.remove("order");
            else o.put("order", at + 1);
        }
        validate(list);
        List<ProviderSettings> effective = effective(list, store.defaultProvider());
        save(list);
        List<String> notices = reload(effective, store.defaultProvider());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("order", names);
        out.put("notices", notices);
        out.put("restartRequired", !notices.isEmpty());
        return out;
    }

    // ---- helpers

    /**
     * The providers as the harness would load them from {@code doc}: environment references expanded, so a variable
     * that is not set on the server is refused here, before anything is saved.
     */
    private List<ProviderSettings> effective(ArrayNode providers, String defaultProvider) {
        ObjectNode doc = JsonNodeFactory.instance.objectNode();
        doc.set("providers", providers);
        if (defaultProvider != null) doc.put("defaultProvider", defaultProvider);
        try {
            var layer = new org.kendar.llm.harness.settings.SettingsLayer(
                    org.kendar.llm.harness.settings.SettingsLayer.Kind.GLOBAL, "admin", doc);
            return HarnessSettingsLoader.loadLayered(() -> List.of(layer), null, System::getenv,
                    FolderTrust.Prompt.NONE, null, w -> { }, new ContentWarnings()).providers();
        } catch (IllegalArgumentException | IllegalStateException e) {
            throw new ApiException(400, e.getMessage());
        }
    }

    /** Applies the providers and the default provider to the running harness; what it cannot apply live is returned. */
    private List<String> reload(List<ProviderSettings> providers, String defaultProvider) {
        try {
            return harness.reloadProviders(providers, defaultProvider).notices();
        } catch (IllegalArgumentException | IllegalStateException e) {
            throw new ApiException(409, "Saved, but not applied to the running server: " + e.getMessage());
        }
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    /** Header names that carry a credential: their value must be an {@code ${ENV_VAR}} reference and is never shown. */
    private static boolean secretHeader(String name) {
        String n = name.toLowerCase(java.util.Locale.ROOT);
        return n.equals("authorization") || n.equals("proxy-authorization") || n.equals("cookie")
                || n.contains("key") || n.contains("token") || n.contains("secret") || n.contains("auth");
    }

    private static final Pattern ENV_REF = Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_]*)}");

    /**
     * Every {@code ${NAME}} in the provider must be on the allowlist. The answer does not depend on whether the
     * variable exists, so the check cannot be used to find out which variables the server has.
     */
    private void refuseUnlistedEnvironment(JsonNode node) {
        if (node.isTextual()) {
            var m = ENV_REF.matcher(node.asText());
            while (m.find()) {
                String name = m.group(1);
                if (!org.kendar.llm.harness.util.Wildcard.matchesAny(config.envAllow(), name)) {
                    throw new ApiException(400, "The environment variable " + name + " may not be referenced here: "
                            + "only the names allowed by jllm.admin.provider-env-allow");
                }
            }
        } else {
            node.forEach(this::refuseUnlistedEnvironment);
        }
    }

    /** {@code pricing}: an object of the four LiteLLM keys, each a finite number >= 0 (USD per token); null clears. */
    private static void refuseBadPricing(Object pricing) {
        if (pricing == null) return;
        if (!(pricing instanceof Map<?, ?> m)) throw new ApiException(400, "pricing must be an object");
        for (Map.Entry<?, ?> e : m.entrySet()) {
            String k = String.valueOf(e.getKey());
            if (!PRICING_KEYS.contains(k)) throw new ApiException(400, "Unknown pricing key '" + k + "'");
            Object v = e.getValue();
            if (v == null) continue;
            if (!(v instanceof Number n) || Double.isNaN(n.doubleValue()) || Double.isInfinite(n.doubleValue())
                    || n.doubleValue() < 0) {
                throw new ApiException(400, "Pricing " + k + " must be a finite number >= 0");
            }
        }
    }

    private static void refuseLiteralSecrets(ObjectNode node) {
        JsonNode key = node.get("apiKey");
        if (key != null && !key.isNull() && !key.asText().isBlank() && !ENV_ONLY.matcher(key.asText()).matches()) {
            throw new ApiException(400, "apiKey must be an ${ENV_VAR} reference: a key is never stored in the settings");
        }
        JsonNode secret = node.path("oauth").get("clientSecret");
        if (secret != null && !secret.isNull() && !ENV_ONLY.matcher(secret.asText()).matches()) {
            throw new ApiException(400, "oauth.clientSecret must be an ${ENV_VAR} reference");
        }
        JsonNode headers = node.get("headers");
        if (headers != null && headers.isObject()) {
            headers.fields().forEachRemaining(e -> {
                if (secretHeader(e.getKey()) && !ENV_ONLY.matcher(e.getValue().asText()).matches()) {
                    throw new ApiException(400, "Header " + e.getKey() + " carries a credential: its value must be an "
                            + "${ENV_VAR} reference");
                }
            });
        }
    }

    /** Builds every provider as the harness would, so a bad combination is refused here and not later. */
    private static void validate(ArrayNode list) {
        List<ProviderSettings> all = new ArrayList<>();
        try {
            for (JsonNode n : list) {
                ProviderSettings p = MAPPER.treeToValue(n, ProviderSettings.class);
                if (p.oauth() != null) p.oauth().validate("Provider '" + p.name() + "'");
                all.add(p);
            }
            new ProviderCatalog(all, MAPPER, 0, OAuthCredentialResolver.none());
        } catch (IllegalArgumentException | com.fasterxml.jackson.core.JsonProcessingException e) {
            Throwable c = e.getCause() != null && e.getCause() instanceof IllegalArgumentException ? e.getCause() : e;
            throw new ApiException(400, c.getMessage() == null ? "Invalid provider" : c.getMessage());
        }
    }

    private JsonNode stored(String name) {
        for (JsonNode p : store.providers()) {
            if (name != null && name.equals(p.path("name").asText())) return p;
        }
        throw new ApiException(404, "Unknown provider " + name);
    }

    private void save(ArrayNode list) {
        try {
            store.putProviders(list);
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, e.getMessage());
        }
    }
}
