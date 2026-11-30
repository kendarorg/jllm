package org.kendar.llm.harness.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.llm.ProviderSettings;
import org.kendar.llm.harness.settings.HarnessSettings;
import org.kendar.llm.harness.settings.OAuthSettings;

import java.net.http.HttpClient;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** The {@code provider:<name>} sources: per-user key, per-user OAuth login and refresh. */
class ProviderAuthTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final HttpClient http = HttpClient.newHttpClient();

    @TempDir
    Path tmp;

    private static ProviderSettings provider(String name, String type, String userAuth, OAuthSettings oauth) {
        return new ProviderSettings(name, type, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, userAuth, oauth, null, null, null);
    }

    private OAuthSources sources(TokenStore store, ProviderSettings... providers) {
        return OAuthSources.from(HarnessSettings.builder().providers(List.of(providers)).build(), store, http, MAPPER,
                true);
    }

    private TokenStore store() {
        return new FileTokenStore(tmp.resolve("tokens"));
    }

    private static HarnessPrincipal user(String id) {
        return new HarnessPrincipal(id, Set.of(), Map.of());
    }

    private static UserInteraction answering(String answer, List<String> prompts) {
        return new UserInteraction() {
            @Override
            public void show(String message) {
            }

            @Override
            public String ask(String prompt) {
                prompts.add(prompt);
                return answer;
            }

            @Override
            public void openUrl(String url) {
            }
        };
    }

    @Test
    void tokenLoginStoresTheKeyWithoutRefreshOrExpiry() {
        OAuthLogin login = new ProviderTokenLogin("work", k -> ProviderTokenLogin.header("openai", k));
        List<String> prompts = new ArrayList<>();
        OAuthToken t = login.login(answering(" sk-1 ", prompts));
        assertEquals("sk-1", t.access());
        assertNull(t.refresh());
        assertEquals(0, t.expiresAt());
        assertEquals(1, prompts.size());
    }

    @Test
    void tokenLoginFailsWhenNoKeyCanBeAsked() {
        OAuthLogin login = new ProviderTokenLogin("work", k -> Map.of());
        assertEquals("unsupported",
                assertThrows(OAuthException.class, () -> login.login(answering(null, new ArrayList<>()))).code());
        assertEquals("invalid_request",
                assertThrows(OAuthException.class, () -> login.login(answering(" ", new ArrayList<>()))).code());
    }

    @Test
    void sourcesAreRegisteredPerUser() {
        OAuthSources s = sources(store(),
                provider("a", "openai", "token", null),
                provider("b", "anthropic", "oauth", new OAuthSettings(null, null, "http://x/authorize",
                        "http://x/token", null, "cid", null, null, null, null, null, null, null)),
                provider("global", "openai", null, null));
        assertEquals(List.of("provider:a", "provider:b"), s.names());
        assertTrue(s.logins().containsKey("provider:a"));
        assertTrue(s.logins().containsKey("provider:b"));
        assertFalse(s.logins().containsKey("provider:global"));
        assertTrue(s.perUser("provider:a"));
        assertTrue(s.perUser("provider:b"));
        assertFalse(s.needsRedirect("provider:a"));
        assertTrue(s.needsRedirect("provider:b"));
        assertFalse(s.serviceAccount("provider:a"));
    }

    @Test
    void perUserKeysAreKeptApartAndShapedByType() {
        TokenStore store = store();
        OAuthSources s = sources(store, provider("a", "anthropic", "token", null),
                provider("o", "openai", "token", null));
        store.put("alice", "provider:a", ProviderTokenLogin.token("key-alice"));
        store.put("bob", "provider:a", ProviderTokenLogin.token("key-bob"));
        store.put("alice", "provider:o", ProviderTokenLogin.token("o-alice"));
        assertEquals(Map.of("x-api-key", "key-alice"), s.resolver().headers(user("alice"), "provider:a"));
        assertEquals(Map.of("x-api-key", "key-bob"), s.resolver().headers(user("bob"), "provider:a"));
        assertEquals(Map.of("Authorization", "Bearer o-alice"), s.resolver().headers(user("alice"), "provider:o"));
        assertThrows(LoginRequiredException.class, () -> s.resolver().headers(user("bob"), "provider:o"));
    }

    @Test
    void oauthLoginAndRefreshAgainstTheFakeServer() throws Exception {
        try (FakeOAuthServer srv = new FakeOAuthServer()) {
            OAuthSettings oauth = new OAuthSettings("device_code", srv.base(), null, null, srv.base() + "/device", "cid", null, null,
                    null, null, null, null, null);
            TokenStore store = store();
            OAuthSources s = sources(store, provider("work", "openai", "oauth", oauth));
            OAuthToken t = s.logins().get("provider:work").login(answering(null, new ArrayList<>()));
            assertEquals("access-1", t.access());
            assertEquals("cid", t.extra().get("client_id"));
            store.put("alice", "provider:work", new OAuthToken(t.access(), t.refresh(), 1, t.extra())); // expired
            Map<String, String> h = s.resolver().headers(user("alice"), "provider:work");
            assertEquals(Map.of("Authorization", "Bearer access-2"), h);
            assertEquals("refresh-2", store.get("alice", "provider:work").orElseThrow().refresh());
            assertTrue(srv.tokenRequests.stream().anyMatch(r -> "refresh_token".equals(r.get("grant_type"))));
        }
    }
}
