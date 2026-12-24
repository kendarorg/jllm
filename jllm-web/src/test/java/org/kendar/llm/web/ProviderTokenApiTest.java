package org.kendar.llm.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.AgentHarnessBuilder;
import org.kendar.llm.harness.auth.FileTokenStore;
import org.kendar.llm.harness.identity.Principal;
import org.kendar.llm.harness.llm.ModelClient;
import org.kendar.llm.harness.llm.ModelRequest;
import org.kendar.llm.harness.llm.ModelResponse;
import org.kendar.llm.harness.llm.ProviderSettings;
import org.kendar.llm.harness.session.InMemoryChatSessionStore;
import org.kendar.llm.harness.settings.HarnessSettings;
import org.kendar.llm.web.commons.ApiException;
import org.kendar.llm.web.commons.JllmProperties;
import org.kendar.llm.web.commons.OAuthApi;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/** The per-user key of an LLM provider through the web API: set, list, test, permission, remove. Never echoed. */
class ProviderTokenApiTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String OK = "{\"choices\":[{\"message\":{\"content\":\"OK\"},\"finish_reason\":\"stop\"}]}";

    @TempDir
    Path root;

    private HttpServer server;
    private AgentHarness harness;
    private final List<String> auths = Collections.synchronizedList(new ArrayList<>());

    private record User(String id, boolean admin) implements Principal {
    }

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", ex -> {
            ex.getRequestBody().readAllBytes();
            auths.add(String.valueOf(ex.getRequestHeaders().getFirst("Authorization")));
            byte[] out = OK.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("content-type", "application/json");
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
        ProviderSettings keyed = new ProviderSettings("work", "openai", url, "global", "m", null, 0, 10, null, null, null,
                null, null, null, null, null, null, "token", null, true, null, null, null, null, null, null, null);
        ProviderSettings plain = new ProviderSettings("plain", "openai", url, "global", "m", null, 0, 10, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
        harness = new AgentHarnessBuilder().modelClient(new ModelClient() {
                    @Override
                    public ModelResponse complete(ModelRequest request) {
                        throw new UnsupportedOperationException();
                    }

                    @Override
                    public String simpleComplete(String chatId, String system, String user, int maxTokens) {
                        return "";
                    }
                }).sessionStore(new InMemoryChatSessionStore()).objectMapper(MAPPER).withoutStandardTools()
                .settings(HarnessSettings.builder().providers(List.of(keyed, plain)).build())
                .tokenStore(new FileTokenStore(root.resolve("tokens"))).build();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private OAuthApi api(Predicate<String> may) {
        return new OAuthApi(harness, new JllmProperties(null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null), may, org.kendar.llm.web.commons.admin.LiteLlmKeys.disabled(), org.kendar.llm.cluster.Cluster.memory());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> entry(Map<String, Object> list, String source) {
        return ((List<Map<String, Object>>) list.get("sources")).stream()
                .filter(m -> source.equals(m.get("source"))).findFirst().orElseThrow();
    }

    @Test
    void aUserSetsTestsAndRemovesTheirKey() {
        OAuthApi api = api(id -> true);
        User rita = new User("rita", false);

        Map<String, Object> before = entry(api.list(rita), "provider:work");
        assertEquals("token", before.get("kind"));
        assertEquals(false, before.get("connected"));
        assertEquals(true, before.get("usesSharedCredential"));
        assertNull(entry(api.list(rita), "provider:work").get("access"), "no token in the list");

        api.setToken("provider:work", " key-rita ", null, rita);
        assertEquals(true, entry(api.list(rita), "provider:work").get("connected"));
        assertFalse(api.list(rita).toString().contains("key-rita"), "the key is never listed");

        assertEquals(true, api.test("provider:work", rita).get("ok"));
        assertEquals(List.of("Bearer key-rita"), auths, "the call carried the key of the user");

        assertEquals(false, entry(api.list(new User("gus", false)), "provider:work").get("connected"),
                "another user has no key");

        api.logout("provider:work", null, rita);
        assertEquals(false, entry(api.list(rita), "provider:work").get("connected"));
    }

    @Test
    void theTestOfAUserWithoutAKeyUsesTheSharedKeyOnlyWhenAllowed() {
        OAuthApi api = api(id -> true);
        assertEquals(true, api.test("provider:work", new User("gus", false)).get("ok"));
        assertEquals(List.of("Bearer global"), auths);
    }

    @Test
    void theTestSaysWhichCredentialServedItAndIsLimitedPerUser() {
        OAuthApi api = api(id -> true);
        User gus = new User("gus", false);
        assertEquals("shared", api.test("provider:work", gus).get("credential"));
        for (int i = 1; i < OAuthApi.TEST_PER_MINUTE; i++) api.test("provider:work", gus);
        assertEquals(429, assertThrows(ApiException.class, () -> api.test("provider:work", gus)).status());
        assertEquals(true, api.test("provider:work", new User("ann", false)).get("ok"), "the limit is per user");
    }

    @Test
    void aRoleThatMayNotOwnAKeyIsRefusedButTheAdminIsNot() {
        OAuthApi api = api(id -> false);
        ApiException e = assertThrows(ApiException.class,
                () -> api.setToken("provider:work", "k", null, new User("rita", false)));
        assertEquals(403, e.status());
        assertEquals(false, entry(api.list(new User("rita", false)), "provider:work").get("canSetToken"));
        api.setToken("provider:work", "k", null, new User("root", true));
        assertEquals(true, entry(api.list(new User("root", true)), "provider:work").get("connected"));
    }

    @Test
    void theAdminSeesTheSharedStateAndOthersOnlyWhetherTheySharedCredentialIsUsed() {
        OAuthApi api = api(id -> true);
        Map<String, Object> admin = entry(api.list(new User("root", true)), "provider:work");
        assertNotNull(admin.get("sharedState"));
        assertNotNull(admin.get("sharedServiceAccount"));
        assertFalse(admin.containsKey("usesSharedCredential"));
        Map<String, Object> user = entry(api.list(new User("rita", false)), "provider:work");
        assertFalse(user.containsKey("sharedState"));
        assertFalse(user.containsKey("sharedServiceAccount"));
        assertFalse(user.containsKey("usesSharedKey"));
    }

    @Test
    void onlyTheAdminChangesTheSharedLogin() {
        OAuthApi api = api(id -> true);
        User rita = new User("rita", false);
        assertEquals(403, assertThrows(ApiException.class, () -> api.logout("provider:work", true, rita)).status());
        assertEquals(403, assertThrows(ApiException.class, () -> api.start("provider:work", null, true, rita)).status());
        assertDoesNotThrow(() -> api.logout("provider:work", true, new User("root", true)));
    }

    @Test
    void badRequestsAreRefused() {
        OAuthApi api = api(id -> true);
        User rita = new User("rita", false);
        assertEquals(400, assertThrows(ApiException.class, () -> api.setToken("provider:work", " ", null, rita)).status());
        assertEquals(404, assertThrows(ApiException.class, () -> api.setToken("provider:nope", "k", null, rita)).status());
        assertEquals(401, assertThrows(ApiException.class, () -> api.setToken("provider:work", "k", null, null)).status());
        assertEquals(404, assertThrows(ApiException.class, () -> api.test("provider:plain", rita)).status(),
                "a provider with no userAuth has no source");
    }
}
