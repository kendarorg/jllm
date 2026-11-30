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
 * list of the settings document, and the state of each user's credential. Only admins get here.
 * <p>
 * A change is saved to the settings document and applied to the running harness
 * ({@link AgentHarness#reloadProviders}): runs in progress keep their client, the next run uses the new definition.
 * What cannot be applied live is returned as {@code notices} ({@code restartRequired} is then true). Secrets are never
 * shown and never accepted as literals: {@code apiKey} and {@code oauth.clientSecret} are {@code ${ENV_VAR}}
 * references; a credential of a user is only ever reported as present or absent.
 */
public class ProviderAdminApi {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    private static final Pattern ENV_ONLY = Pattern.compile("\\$\\{[A-Za-z_][A-Za-z0-9_]*}");
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}");
    /** The fields the admin screen edits; any other key of a stored provider is kept as it is. */
    private static final Set<String> EDITABLE = Set.of("type", "baseUrl", "apiKey", "model", "maxTokens",
            "contextTokens", "order", "fast", "stream", "smallModel", "temperature", "userAuth", "oauth",
            "allowGlobalFallback", "headers");

    private final VirtualConfigProvider config;
    private final AgentHarness harness;
    private final UserRepository users;
    private final List<Pattern> envAllow;

    /**
     * @param envAllow the environment variable names an admin may reference as {@code ${NAME}} anywhere in a provider
     *                 (key, URL, headers, OAuth block): exact names, or with {@code *} as wildcard. The server's other
     *                 variables (database password, signing keys) cannot be sent to an admin-chosen URL this way.
     */
    public ProviderAdminApi(VirtualConfigProvider config, AgentHarness harness, UserRepository users,
                            List<String> envAllow) {
        this.config = config;
        this.harness = harness;
        this.users = users;
        List<Pattern> p = new ArrayList<>();
        for (String a : envAllow == null ? List.<String>of() : envAllow) {
            if (a == null || a.isBlank()) continue;
            StringBuilder re = new StringBuilder();
            for (String part : a.trim().split("\\*", -1)) {
                if (re.length() > 0) re.append(".*");
                re.append(Pattern.quote(part));
            }
            p.add(Pattern.compile(re.toString()));
        }
        this.envAllow = List.copyOf(p);
    }

    // ---- read

    /** The providers of the settings document with the state of their per-user credentials. Never a secret. */
    public List<Map<String, Object>> list() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (JsonNode p : storedProviders()) out.add(view(p));
        return out;
    }

    private Map<String, Object> view(JsonNode p) {
        Map<String, Object> m = new LinkedHashMap<>();
        String name = p.path("name").asText();
        m.put("name", name);
        for (String k : List.of("type", "baseUrl", "model", "maxTokens", "contextTokens", "order", "fast", "stream",
                "smallModel", "temperature", "userAuth", "allowGlobalFallback")) {
            if (p.hasNonNull(k)) m.put(k, MAPPER.convertValue(p.get(k), Object.class));
        }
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
        if (name == null || !NAME.matcher(name).matches()) {
            throw new ApiException(400, "Provider name: 1-64 of letters, digits, '_', '.' and '-'");
        }
        if (body == null) throw new ApiException(400, "No provider given");
        for (String k : body.keySet()) {
            if (!EDITABLE.contains(k)) throw new ApiException(400, "Unknown provider field '" + k + "'");
        }
        ObjectNode doc = settings();
        ArrayNode list = providersOf(doc);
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
        List<ProviderSettings> effective = effective(doc);
        save(doc);
        Map<String, Object> out = view(node);
        List<String> notices = reload(effective);
        out.put("notices", notices);
        out.put("restartRequired", !notices.isEmpty());
        out.put("orphanedCredentials", forgetAll ? 0 : orphaned);
        out.put("forgotten", forgetAll ? orphaned : 0);
        return out;
    }

    /** {@code DELETE /api/admin/providers/{name}}: removes it from the settings document (applies after a restart). */
    public void delete(String name, boolean forgetAll) {
        stored(name);
        ObjectNode doc = settings();
        ArrayNode list = providersOf(doc);
        for (int i = list.size() - 1; i >= 0; i--) {
            if (name.equals(list.get(i).path("name").asText())) list.remove(i);
        }
        validate(list);
        List<ProviderSettings> effective = effective(doc);
        if (forgetAll) {
            String source = "provider:" + name;
            connected(source).forEach(id -> harness.auth().tokenStore().remove(id, source));
        }
        save(doc);
        reload(effective);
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

    // ---- helpers

    /**
     * The providers as the harness would load them from {@code doc}: environment references expanded, so a variable
     * that is not set on the server is refused here, before anything is saved.
     */
    private List<ProviderSettings> effective(ObjectNode doc) {
        try {
            var layer = new org.kendar.llm.harness.settings.SettingsLayer(
                    org.kendar.llm.harness.settings.SettingsLayer.Kind.GLOBAL, "admin", doc);
            return HarnessSettingsLoader.loadLayered(() -> List.of(layer), null, System::getenv,
                    FolderTrust.Prompt.NONE, null, w -> { }, new ContentWarnings()).providers();
        } catch (IllegalArgumentException | IllegalStateException e) {
            throw new ApiException(400, e.getMessage());
        }
    }

    /** Applies the providers to the running harness; what it cannot apply live is returned. */
    private List<String> reload(List<ProviderSettings> providers) {
        try {
            return harness.reloadProviders(providers).notices();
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
                if (envAllow.stream().noneMatch(a -> a.matcher(name).matches())) {
                    throw new ApiException(400, "The environment variable " + name + " may not be referenced here: "
                            + "only the names allowed by jllm.admin.provider-env-allow");
                }
            }
        } else {
            node.forEach(this::refuseUnlistedEnvironment);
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

    private ObjectNode settings() {
        JsonNode d = config.settingsDocument();
        return d != null && d.isObject() ? (ObjectNode) d.deepCopy() : JsonNodeFactory.instance.objectNode();
    }

    private static ArrayNode providersOf(ObjectNode doc) {
        JsonNode p = doc.get("providers");
        if (p instanceof ArrayNode a) return a;
        return doc.putArray("providers");
    }

    private List<JsonNode> storedProviders() {
        List<JsonNode> out = new ArrayList<>();
        JsonNode p = config.settingsDocument().path("providers");
        p.forEach(out::add);
        return out;
    }

    private JsonNode stored(String name) {
        return storedProviders().stream().filter(p -> name != null && name.equals(p.path("name").asText()))
                .findFirst().orElseThrow(() -> new ApiException(404, "Unknown provider " + name));
    }

    private void save(ObjectNode doc) {
        try {
            config.putSettings(doc);
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, e.getMessage());
        }
    }
}
