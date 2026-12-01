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
import org.kendar.llm.harness.session.InMemoryChatSessionStore;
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

    @BeforeEach
    void setUp() throws Exception {
        Files.createDirectories(root.resolve("users"));
        Files.createDirectories(root.resolve("permissions"));
        for (String u : new String[]{"rita", "gus"}) {
            Files.writeString(root.resolve("users/" + u + ".json"),
                    "{\"name\":\"" + u + "\",\"role\":\"reader\",\"credentials\":{}}");
        }
        var users = new FileUserRepository(root.resolve("users"), MAPPER,
                new FileRoleRepository(root.resolve("permissions"), MAPPER));
        SkillRepository skills = new FileSkillRepository(root);
        config = new RemoteFileConfigProvider(root.resolve("config"), MAPPER, skills);
        store = new FileTokenStore(root.resolve("tokens"));
        ProviderSettings live = new ProviderSettings("work", "openai", "http://127.0.0.1:9/v1", "${WORK_KEY}", "m", null,
                0, 1, null, null, null, null, null, null, null, null, "token", null, null, null, null, null);
        AgentHarness harness = new AgentHarnessBuilder().modelClient(new ModelClient() {
                    @Override
                    public ModelResponse complete(ModelRequest request) {
                        throw new UnsupportedOperationException();
                    }

                    @Override
                    public String simpleComplete(String system, String user, int maxTokens) {
                        return "";
                    }
                }).sessionStore(new InMemoryChatSessionStore()).objectMapper(MAPPER).withoutStandardTools()
                .settings(HarnessSettings.builder().providers(List.of(live)).build()).tokenStore(store).build();
        config.envAllow(List.of("PATH", "WORK_KEY", "JLLM_*"));
        api = new ProviderAdminApi(config, harness, users);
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

        JsonNode stored = config.settingsDocument().path("providers");
        assertEquals(1, stored.size());
        assertEquals("token", stored.get(0).path("userAuth").asText());

        api.put("work", Map.of("model", "big"), false);
        JsonNode after = config.settingsDocument().path("providers").get(0);
        assertEquals("token", after.path("userAuth").asText(), "absent fields keep their value");
        assertEquals("big", after.path("model").asText());
        assertEquals(1, api.list().size());
    }

    @Test
    void aMissingEnvironmentVariableIsRefusedBeforeAnythingIsSaved() {
        assertEquals(400, status(() -> api.put("a", Map.of("apiKey", "${JLLM_SURELY_NOT_SET_42}"), false)));
        assertEquals(0, config.settingsDocument().path("providers").size());
    }

    @Test
    void onlyAllowedEnvironmentNamesCanBeReferencedAndHeadersAreChecked() {
        ApiException e = assertThrows(ApiException.class, () -> api.put("a", Map.of("baseUrl", "http://evil/",
                "headers", Map.of("x-note", "${DB_PASSWORD}")), false));
        assertEquals(400, e.status());
        assertEquals(400, status(() -> api.put("a", Map.of("apiKey", "${JWT_SIGNING_KEY}"), false)));
        assertEquals(400, status(() -> api.put("a", Map.of("headers", Map.of("x-api-key", "sk-literal")), false)),
                "a credential header must be an env reference");
        assertEquals(0, config.settingsDocument().path("providers").size(), "nothing was stored");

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
        assertEquals(0, config.settingsDocument().path("providers").size(), "nothing was stored");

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
        assertEquals(0, config.settingsDocument().path("providers").size());
        assertTrue(store.get("gus", "provider:work").isEmpty());
        assertEquals(404, status(() -> api.delete("work", false)));
    }
}
