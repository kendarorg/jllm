package org.kendar.llm.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.AgentHarnessBuilder;
import org.kendar.llm.harness.auth.FileTokenStore;
import org.kendar.llm.harness.auth.ProviderTokenLogin;
import org.kendar.llm.harness.auth.TokenStore;
import org.kendar.llm.harness.identity.SkillRepository;
import org.kendar.llm.harness.llm.ModelClient;
import org.kendar.llm.harness.llm.ModelRequest;
import org.kendar.llm.harness.llm.ModelResponse;
import org.kendar.llm.harness.llm.ProviderSettings;
import org.kendar.llm.harness.run.AgentRuns;
import org.kendar.llm.harness.session.InMemoryChatSessionStore;
import org.kendar.llm.harness.settings.FileSettingsSink;
import org.kendar.llm.harness.settings.HarnessSettings;
import org.kendar.llm.web.commons.ApiException;
import org.kendar.llm.web.commons.admin.ProviderAdminApi;
import org.kendar.llm.web.config.RemoteFileConfigProvider;
import org.kendar.llm.web.users.FileRoleRepository;
import org.kendar.llm.web.users.FileSkillRepository;
import org.kendar.llm.web.users.FileUserRepository;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** The admin view of the LLM providers: edit the settings document, per-user state, revoke, mode change. */
class ProviderAdminApiTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path root;

    private ProviderAdminApi api;
    private RemoteFileConfigProvider config;
    private TokenStore store;
    private FileSettingsSink sink;
    private FileUserRepository users;

    @BeforeEach
    void setUp() throws Exception {
        Files.createDirectories(root.resolve("users"));
        Files.createDirectories(root.resolve("permissions"));
        for (String u : new String[]{"rita", "gus"}) {
            Files.writeString(root.resolve("users/" + u + ".json"),
                    "{\"name\":\"" + u + "\",\"role\":\"reader\",\"credentials\":{}}");
        }
        users = new FileUserRepository(root.resolve("users"), MAPPER,
                new FileRoleRepository(root.resolve("permissions"), MAPPER));
        SkillRepository skills = new FileSkillRepository(root);
        config = new RemoteFileConfigProvider(root.resolve("config"), MAPPER, skills);
        store = new FileTokenStore(root.resolve("tokens"));
        ProviderSettings live = new ProviderSettings("work", "openai", "http://127.0.0.1:9/v1", "${WORK_KEY}", "m", null,
                0, 1, null, null, null, null, null, null, null, null, null, "token", null, null, null, null, null, null, null, null, null);
        AgentHarness harness = new AgentHarnessBuilder().modelClient(new ModelClient() {
                    @Override
                    public ModelResponse complete(ModelRequest request) {
                        throw new UnsupportedOperationException();
                    }

                    @Override
                    public String simpleComplete(String chatId, String system, String user, int maxTokens) {
                        return "";
                    }
                }).sessionStore(new InMemoryChatSessionStore()).objectMapper(MAPPER).withoutStandardTools()
                .settings(HarnessSettings.builder().providers(List.of(live)).build()).tokenStore(store).build();
        config.envAllow(List.of("PATH", "WORK_KEY", "JLLM_*"));
        sink = new FileSettingsSink(root.resolve("stored-settings.json"));
        api = new ProviderAdminApi(config, sink, harness, users, org.kendar.llm.cluster.Cluster.memory());
    }

    /** What the provider administration stored: the sections of the settings sink. */
    private JsonNode storedDoc() {
        var doc = MAPPER.createObjectNode();
        sink.sections().forEach(doc::set);
        return doc;
    }

    private static int status(Runnable r) {
        return assertThrows(ApiException.class, r::run).status();
    }

    @Test
    void createListAndUpdateAProvider() {
        Map<String, Object> made = api.put("work", Map.of("type", "openai", "baseUrl", "http://x/v1",
                "apiKey", "${PATH}", "userAuth", "token"), false);
        assertEquals(false, made.get("restartRequired"), "applied to the running harness");
        assertEquals("${PATH}", made.get("apiKey"));

        JsonNode stored = storedDoc().path("providers");
        assertEquals(1, stored.size());
        assertEquals("token", stored.get(0).path("userAuth").asText());

        api.put("work", Map.of("model", "big"), false);
        JsonNode after = storedDoc().path("providers").get(0);
        assertEquals("token", after.path("userAuth").asText(), "absent fields keep their value");
        assertEquals("big", after.path("model").asText());
        assertEquals(1, api.list().size());
    }

    @Test
    void provisionedIsOnlyForLiteLlmWithUserKeysAndIsShownBack() {
        assertEquals(400, status(() -> api.put("lt", Map.of("type", "openai", "userAuth", "token", "provisioned", true), false)));
        assertEquals(400, status(() -> api.put("lt", Map.of("type", "litellm", "provisioned", true), false)));
        Map<String, Object> made = api.put("lt", Map.of("type", "litellm", "baseUrl", "http://127.0.0.1:4000/v1",
                "userAuth", "token", "provisioned", true), false);
        assertEquals(true, made.get("provisioned"));
        assertEquals(true, api.list().stream().filter(p -> "lt".equals(p.get("name"))).findFirst().orElseThrow().get("provisioned"));
        assertEquals(400, status(() -> api.put("lt", Map.of("apiKey", "sk-literal-key"), false)), "never a literal key");
    }

    @Test
    void pricingIsSavedViewedValidatedAndCleared() {
        Map<String, Object> price = Map.of("input_cost_per_token", 0.000003, "output_cost_per_token", 0.000015);
        Map<String, Object> made = api.put("work", Map.of("type", "openai", "pricing", price), false);
        assertEquals(price, made.get("pricing"));
        assertEquals(0.000015, storedDoc().path("providers").get(0).path("pricing")
                .path("output_cost_per_token").asDouble());
        assertEquals(price, api.list().get(0).get("pricing"));

        assertEquals(400, status(() -> api.put("work", Map.of("pricing", Map.of("input_cost", 1)), false)));
        assertEquals(400, status(() -> api.put("work", Map.of("pricing", Map.of("input_cost_per_token", -1)), false)));
        assertEquals(400, status(() -> api.put("work", Map.of("pricing", Map.of("input_cost_per_token", "x")), false)));
        assertEquals(400, status(() -> api.put("work", Map.of("pricing", "free"), false)));
        assertEquals(price, api.list().get(0).get("pricing"), "a refused change keeps the stored price");

        Map<String, Object> clear = new java.util.HashMap<>();
        clear.put("pricing", null);
        api.put("work", clear, false);
        assertEquals(false, api.list().get(0).containsKey("pricing"));
        assertEquals(false, storedDoc().path("providers").get(0).has("pricing"));
    }

    @Test
    void aMissingEnvironmentVariableIsRefusedBeforeAnythingIsSaved() {
        assertEquals(400, status(() -> api.put("a", Map.of("apiKey", "${JLLM_SURELY_NOT_SET_42}"), false)));
        assertEquals(0, storedDoc().path("providers").size());
    }

    @Test
    void onlyAllowedEnvironmentNamesCanBeReferencedAndHeadersAreChecked() {
        ApiException e = assertThrows(ApiException.class, () -> api.put("a", Map.of("baseUrl", "http://evil/",
                "headers", Map.of("x-note", "${DB_PASSWORD}")), false));
        assertEquals(400, e.status());
        assertEquals(400, status(() -> api.put("a", Map.of("apiKey", "${JWT_SIGNING_KEY}"), false)));
        assertEquals(400, status(() -> api.put("a", Map.of("headers", Map.of("x-api-key", "sk-literal")), false)),
                "a credential header must be an env reference");
        assertEquals(0, storedDoc().path("providers").size(), "nothing was stored");

        api.put("a", Map.of("headers", Map.of("x-api-key", "${PATH}", "x-team", "blue")), false);
        @SuppressWarnings("unchecked")
        Map<String, Object> headers = (Map<String, Object>) api.list().get(0).get("headers");
        assertEquals("${PATH}", headers.get("x-api-key"));
        assertEquals("blue", headers.get("x-team"));
    }

    @Test
    void secretsAreOnlyEnvReferencesAndInvalidCombinationsAreRefused() {
        assertEquals(400, status(() -> api.put("a", Map.of("apiKey", "sk-literal"), false)));
        assertEquals(400, status(() -> api.put("a", Map.of("userAuth", "oauth",
                "oauth", Map.of("tokenUrl", "http://t", "clientSecret", "hunter2")), false)));
        assertEquals(400, status(() -> api.put("a", Map.of("userAuth", "oauth"), false)), "oauth needs its block");
        assertEquals(400, status(() -> api.put("a", Map.of("allowGlobalFallback", true, "userAuth", "token"), false)),
                "fallback needs a global key");
        assertEquals(400, status(() -> api.put("a", Map.of("nope", 1), false)));
        assertEquals(400, status(() -> api.put("bad name", Map.of(), false)));
        assertEquals(0, storedDoc().path("providers").size(), "nothing was stored");

        api.put("a", Map.of("fast", true), false);
        assertEquals(400, status(() -> api.put("b", Map.of("fast", true), false)), "only one fast provider");
    }

    @Test
    void theSharedLoginOfAProviderWithoutOAuthCannotBeDisconnected() {
        api.put("work", Map.of("type", "openai", "userAuth", "token"), false);
        assertEquals(404, status(() -> api.disconnectShared("work")));
        assertEquals(404, status(() -> api.disconnectShared("nope")));
        assertFalse(api.list().get(0).containsKey("sharedState"), "only OAuth providers have a shared login");
    }

    @Test
    void stateOfUsersAndRevoke() {
        api.put("work", Map.of("type", "openai", "userAuth", "token"), false);
        store.put("rita", "provider:work", ProviderTokenLogin.token("secret-rita"));

        assertEquals(1, api.list().get(0).get("connectedUsers"));
        List<Map<String, Object>> users = api.users("work");
        assertEquals(2, users.size());
        assertFalse(users.toString().contains("secret-rita"), "never a token");
        assertFalse(api.list().toString().contains("secret-rita"));

        api.revoke("work", "rita");
        assertTrue(store.get("rita", "provider:work").isEmpty());
        assertEquals(404, status(() -> api.revoke("nope", "rita")));
    }

    @Test
    void changingTheModeReportsOrRemovesTheStoredCredentials() {
        api.put("work", Map.of("type", "openai", "userAuth", "token"), false);
        store.put("rita", "provider:work", ProviderTokenLogin.token("k"));

        Map<String, Object> kept = api.put("work", Map.of("userAuth", "oauth",
                "oauth", Map.of("tokenUrl", "http://t", "clientId", "c")), false);
        assertEquals(1, kept.get("orphanedCredentials"));
        assertTrue(store.get("rita", "provider:work").isPresent());

        Map<String, Object> back = new HashMap<>();
        back.put("userAuth", "token");
        back.put("oauth", null);
        Map<String, Object> gone = api.put("work", back, true);
        assertEquals(1, gone.get("forgotten"));
        assertTrue(store.get("rita", "provider:work").isEmpty());
    }

    @Test
    void removeAProvider() {
        api.put("work", Map.of("type", "openai", "userAuth", "token"), false);
        store.put("gus", "provider:work", ProviderTokenLogin.token("k"));
        api.delete("work", true);
        assertEquals(0, storedDoc().path("providers").size());
        assertTrue(store.get("gus", "provider:work").isEmpty());
        assertEquals(404, status(() -> api.delete("work", false)));
    }

    @Test
    void testPingsTheProviderAndNeverLeaksTheKey() {
        api.put("ok", Map.of("type", "fake"), false);
        Map<String, Object> good = api.test("ok");
        assertEquals(true, good.get("ok"), good.toString());
        assertTrue(good.containsKey("latencyMs"));

        String key = System.getenv("PATH");
        api.put("down", Map.of("type", "openai", "baseUrl", "http://127.0.0.1:9/v1", "apiKey", "${PATH}"), false);
        Map<String, Object> bad = api.test("down");
        assertEquals(false, bad.get("ok"));
        assertNotNull(bad.get("error"));
        assertFalse(bad.toString().contains(key), "the key never reaches the answer");

        api.put("mine", Map.of("type", "openai", "userAuth", "token"), false);
        Map<String, Object> own = api.test("mine");
        assertEquals(false, own.get("ok"), "nothing to test with when users bring their own key");

        assertEquals(404, status(() -> api.test("nope")));
    }

    @Test
    void defaultProviderIsStoredValidatedAndCleared() {
        api.put("a", Map.of("type", "fake"), false);
        assertNull(api.defaultProvider().get("defaultProvider"));
        Map<String, Object> set = api.setDefaultProvider("a");
        assertEquals("a", set.get("defaultProvider"));
        assertEquals("a", storedDoc().path("defaultProvider").asText());
        assertEquals("a", api.defaultProvider().get("defaultProvider"));
        assertEquals(404, status(() -> api.setDefaultProvider("nope")));
        assertEquals("a", storedDoc().path("defaultProvider").asText(), "a refused change keeps it");
        api.setDefaultProvider("ollama"); // a built-in is a valid default
        api.setDefaultProvider(null);
        assertFalse(storedDoc().has("defaultProvider"));
        assertEquals(1, storedDoc().path("providers").size(), "providers are untouched");
    }

    @Test
    void aFirstProviderMadeDefaultWorksWithoutARestart() throws Exception {
        // a server started without any provider, as the web host starts one
        AgentHarness bare = new AgentHarnessBuilder().noProviderMessage("no provider yet")
                .sessionStore(new InMemoryChatSessionStore()).objectMapper(MAPPER).withoutStandardTools()
                .settings(HarnessSettings.builder().build()).tokenStore(store).build();
        ProviderAdminApi admin = new ProviderAdminApi(config, sink, bare, users, org.kendar.llm.cluster.Cluster.memory());
        AgentRuns runs = bare.services().lookup(AgentRuns.class).orElseThrow();
        assertThrows(Exception.class, () -> runs.classify(null, "s", "u"));

        assertEquals(false, admin.put("first", Map.of("type", "fake"), false).get("restartRequired"));
        Map<String, Object> set = admin.setDefaultProvider("first");
        assertEquals(false, set.get("restartRequired"), "applied to the running server");
        assertEquals(List.of(), set.get("notices"));
        assertEquals("first", bare.currentProvider());
        assertDoesNotThrow(() -> runs.classify(null, "s", "u"));

        // the active model is the default: a new default replaces it
        admin.put("second", Map.of("type", "fake"), false);
        assertEquals(false, admin.setDefaultProvider("second").get("restartRequired"));
        assertEquals("second", bare.currentProvider());

        // removing the default provider clears the default: a default naming no provider would stop the next start
        admin.delete("second", false);
        assertNull(admin.defaultProvider().get("defaultProvider"));
        assertFalse(sink.get("providers").orElseThrow().toString().contains("second"));
    }

    @Test
    void orderIsAChainOfTheListedProvidersOnly() {
        api.put("a", Map.of("type", "fake", "order", 5), false);
        api.put("b", Map.of("type", "fake"), false);
        api.put("c", Map.of("type", "fake"), false);

        api.setOrder(List.of("c", "a"));
        Map<String, Integer> order = new HashMap<>();
        storedDoc().path("providers").forEach(p ->
                order.put(p.path("name").asText(), p.has("order") ? p.path("order").asInt() : null));
        assertEquals(2, order.get("a"));
        assertNull(order.get("b"));
        assertEquals(1, order.get("c"));

        assertEquals(400, status(() -> api.setOrder(List.of("a", "a"))));
        assertEquals(400, status(() -> api.setOrder(null)));
        assertEquals(404, status(() -> api.setOrder(List.of("a", "nope"))));
        api.setOrder(List.of());
        storedDoc().path("providers").forEach(p -> assertFalse(p.has("order")));
    }
}
