package org.kendar.llm.harness.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.llm.ProviderAuth;
import org.kendar.llm.harness.llm.ProviderSettings;
import org.kendar.llm.harness.settings.OAuthSettings;

import java.net.http.HttpClient;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** The shared credential of a provider: shared OAuth login, service token, fallback rules, failures. */
class SharedProviderCredentialTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String SRC = "provider:work";
    private static final long FAR = System.currentTimeMillis() / 1000 + 100_000;
    private final HttpClient http = HttpClient.newHttpClient();

    @TempDir
    Path tmp;

    private static HarnessPrincipal user(String id) {
        return new HarnessPrincipal(id, Set.of(), Map.of());
    }

    private static OAuthSettings oauth(FakeOAuthServer srv, String flow) {
        return new OAuthSettings(flow, srv.base(), null, null, srv.base() + "/device", "cid", null, null, null, null,
                null, null, null);
    }

    private static ProviderSettings provider(OAuthSettings oauth, String globalKey, Boolean fallback) {
        return new ProviderSettings("work", "openai", null, globalKey, null, null, null, null, null, null, null, null, null,
                null, null, null, null, "oauth", oauth, fallback, null, null, null, null, null, null, null);
    }

    private OAuthSources sources(TokenStore store, ProviderSettings p) {
        return OAuthSources.from(List.of(), List.of(), List.of(p), store, http, MAPPER, true);
    }

    private TokenStore store() {
        return new FileTokenStore(tmp.resolve("tokens"));
    }

    private static OAuthToken token(String access, String refresh, long expiresAt) {
        return new OAuthToken(access, refresh, expiresAt, Map.of());
    }

    private static ProviderAuth auth(ProviderSettings p, OAuthSources s, List<String> kinds) {
        return new ProviderAuth(p, s.resolver()).onCredential((user, kind) -> kinds.add(kind));
    }

    private static String bearer(ProviderAuth a, String user) {
        return a.bind(user(user)).headers().get("Authorization");
    }

    @Test
    void aMultiUserHostRefusesACallWithNoCallerInsteadOfUsingTheGlobalKey() throws Exception {
        ProviderSettings token = new ProviderSettings("work", "openai", null, "gk", null, null, null, null, null, null, null,
                null, null, null, null, null, null, "token", null, false, null, null, null, null, null, null, null);
        TokenStore store = store();
        OAuthSources s = sources(store, token);
        ProviderAuth a = new ProviderAuth(token, s.resolver());
        assertTrue(a.canAuthenticate(null), "single user: no caller means the global key");
        assertEquals("Bearer gk", a.bind(null).headers().get("Authorization"));

        s.resolver().callerRequired(true);
        assertFalse(a.canAuthenticate(null));
        assertThrows(org.kendar.llm.harness.auth.LoginRequiredException.class, () -> a.bind(null).headers());
    }

    @Test
    void sharedLoginIsRefreshedAndUsedByAUserWithoutCredential() throws Exception {
        try (FakeOAuthServer srv = new FakeOAuthServer()) {
            TokenStore store = store();
            ProviderSettings p = provider(oauth(srv, "device_code"), "gk", true);
            OAuthSources s = sources(store, p);
            store.put(null, SRC, token("old", "r1", 1)); // expired, refreshable
            List<String> kinds = new ArrayList<>();
            ProviderAuth a = auth(p, s, kinds);
            assertTrue(a.canAuthenticate(user("bob")));
            assertEquals("Bearer access-1", bearer(a, "bob"));
            assertEquals(List.of("shared"), kinds);
            assertEquals("refresh-1", store.get(null, SRC).orElseThrow().refresh());
            assertEquals("connected", s.sharedState(SRC));
            assertTrue(s.usesSharedCredential(SRC, user("u1")));
        }
    }

    @Test
    void sharedCredentialIsUsedOnlyWithTheFallback() throws Exception {
        try (FakeOAuthServer srv = new FakeOAuthServer()) {
            TokenStore store = store();
            ProviderSettings p = provider(oauth(srv, "device_code"), "gk", null);
            OAuthSources s = sources(store, p);
            store.put(null, SRC, token("shared", null, FAR));
            ProviderAuth a = auth(p, s, new ArrayList<>());
            assertFalse(a.canAuthenticate(user("bob")));
            assertThrows(LoginRequiredException.class, () -> bearer(a, "bob"));
            assertFalse(s.usesSharedCredential(SRC, user("u1")));
        }
    }

    @Test
    void sharedCredentialCanBeRestrictedToUsersOrRoles() throws Exception {
        try (FakeOAuthServer srv = new FakeOAuthServer()) {
            TokenStore store = store();
            OAuthSettings o = new OAuthSettings("device_code", srv.base(), null, null, srv.base() + "/device", "cid",
                    null, null, null, null, null, null, null, List.of("carol", "role:staff"));
            ProviderSettings p = provider(o, "gk", true);
            OAuthSources s = sources(store, p);
            store.put(null, SRC, token("shared", null, FAR));
            store.put("dave", SRC, token("dave-tok", null, FAR));
            ProviderAuth a = auth(p, s, new ArrayList<>());
            HarnessPrincipal staff = new HarnessPrincipal("erin", Set.of("staff"), Map.of());
            assertEquals("Bearer shared", bearer(a, "carol"));
            assertEquals("Bearer shared", a.bind(staff).headers().get("Authorization"));
            assertTrue(s.usesSharedCredential(SRC, staff));
            // not listed: refused with a clear message, never the global key
            assertFalse(a.canAuthenticate(user("bob")));
            assertFalse(s.usesSharedCredential(SRC, user("bob")));
            SharedCredentialUnavailableException e =
                    assertThrows(SharedCredentialUnavailableException.class, () -> bearer(a, "bob"));
            assertTrue(e.getMessage().contains("not available to you"), e.getMessage());
            // own login is never affected
            assertEquals("Bearer dave-tok", bearer(a, "dave"));
        }
    }

    @Test
    void ownCredentialWinsOverTheSharedOne() throws Exception {
        try (FakeOAuthServer srv = new FakeOAuthServer()) {
            TokenStore store = store();
            ProviderSettings p = provider(oauth(srv, "device_code"), "gk", true);
            OAuthSources s = sources(store, p);
            store.put(null, SRC, token("shared", null, FAR));
            store.put("alice", SRC, token("alice-tok", null, FAR));
            List<String> kinds = new ArrayList<>();
            ProviderAuth a = auth(p, s, kinds);
            assertEquals("Bearer alice-tok", bearer(a, "alice"));
            assertEquals("Bearer shared", bearer(a, "bob"));
            assertEquals(List.of("user", "shared"), kinds);
        }
    }

    @Test
    void aUser401NeverFallsBackToTheSharedCredential() throws Exception {
        try (FakeOAuthServer srv = new FakeOAuthServer()) {
            TokenStore store = store();
            ProviderSettings p = provider(oauth(srv, "device_code"), "gk", true);
            OAuthSources s = sources(store, p);
            store.put(null, SRC, token("shared", null, FAR));
            store.put("alice", SRC, token("alice-tok", "ar", FAR));
            AuthProvider bound = auth(p, s, new ArrayList<>()).bind(user("alice"));
            assertEquals("Bearer alice-tok", bound.headers().get("Authorization"));
            bound.onUnauthorized();
            assertEquals("Bearer access-1", bound.headers().get("Authorization")); // refreshed, not the shared one
            assertEquals("shared", store.get(null, SRC).orElseThrow().access());
        }
    }

    @Test
    void sharedRefreshFailureNeverUsesTheGlobalKeyAndSparesOwnCredentials() throws Exception {
        try (FakeOAuthServer srv = new FakeOAuthServer()) {
            TokenStore store = store();
            ProviderSettings p = provider(oauth(srv, "device_code"), "gk", true);
            OAuthSources s = sources(store, p);
            store.put(null, SRC, token("old", "r1", 1));
            store.put("alice", SRC, token("alice-tok", null, FAR));
            List<String> kinds = new ArrayList<>();
            ProviderAuth a = auth(p, s, kinds);
            srv.refreshError = "temporarily_unavailable";
            SharedCredentialUnavailableException e = assertThrows(SharedCredentialUnavailableException.class,
                    () -> bearer(a, "bob"));
            assertEquals("Shared account for work is unavailable: connect your own account or contact the administrator",
                    e.getMessage());
            assertEquals("failed", s.sharedState(SRC));
            assertTrue(kinds.isEmpty());
            assertEquals("Bearer alice-tok", bearer(a, "alice"));

            // revoked: the stored login is dropped, still never the global key
            srv.refreshError = "invalid_grant";
            assertThrows(SharedCredentialUnavailableException.class, () -> bearer(a, "bob"));
            assertTrue(store.get(null, SRC).isEmpty());
            assertThrows(SharedCredentialUnavailableException.class, () -> bearer(a, "bob"));
            assertEquals("failed", s.sharedState(SRC));

            // a new login clears the failure
            store.put(null, SRC, token("fresh", null, FAR));
            s.resolver().forget(null, SRC);
            assertEquals("connected", s.sharedState(SRC));
            assertEquals("Bearer fresh", bearer(a, "bob"));
        }
    }

    @Test
    void clientCredentialsProviderFetchesAndRenewsTheServiceToken() throws Exception {
        try (FakeOAuthServer srv = new FakeOAuthServer()) {
            TokenStore store = store();
            ProviderSettings p = provider(oauth(srv, "client_credentials"), null, true);
            OAuthSources s = sources(store, p);
            assertTrue(s.perUser(SRC));
            assertFalse(s.serviceAccount(SRC));
            assertTrue(s.sharedServiceAccount(SRC));
            assertEquals("service-ok", s.sharedState(SRC));
            assertTrue(s.usesSharedCredential(SRC, user("u1")));
            store.put("alice", SRC, token("alice-tok", null, FAR));
            List<String> kinds = new ArrayList<>();
            ProviderAuth a = auth(p, s, kinds);
            assertTrue(a.canAuthenticate(user("bob")));
            assertEquals("Bearer access-1", bearer(a, "bob"));
            assertEquals("Bearer access-1", bearer(a, "bob")); // cached
            assertEquals("Bearer alice-tok", bearer(a, "alice"));
            assertEquals(List.of("shared", "shared", "user"), kinds);
            assertEquals(1, srv.tokenRequests.stream()
                    .filter(r -> "client_credentials".equals(r.get("grant_type"))).count());
            s.resolver().sharedUnauthorized(SRC); // a 401 drops the cached token
            assertEquals("Bearer access-2", bearer(a, "bob"));
        }
    }

    @Test
    void clientCredentialsTokenIsRenewedBeforeExpiry() throws Exception {
        try (FakeOAuthServer srv = new FakeOAuthServer()) {
            srv.expiresIn = 30; // inside the 60 s skew: renewed at each call
            ProviderSettings p = provider(oauth(srv, "client_credentials"), null, true);
            OAuthSources s = sources(store(), p);
            assertEquals("Bearer access-1", s.resolver().sharedHeaders(SRC).get("Authorization"));
            assertEquals("Bearer access-2", s.resolver().sharedHeaders(SRC).get("Authorization"));
        }
    }

    @Test
    void clientCredentialsFailureIsReportedAsFailedAndNeverUsesTheGlobalKey() throws Exception {
        ProviderSettings p;
        OAuthSources s;
        try (FakeOAuthServer srv = new FakeOAuthServer()) {
            p = provider(oauth(srv, "client_credentials"), "gk", true);
            s = sources(store(), p);
        } // the server is gone: the fetch fails
        ProviderAuth a = auth(p, s, new ArrayList<>());
        assertThrows(SharedCredentialUnavailableException.class, () -> bearer(a, "bob"));
        assertEquals("failed", s.sharedState(SRC));
    }

    @Test
    void clientCredentialsWithoutFallbackAsksToConnect() throws Exception {
        try (FakeOAuthServer srv = new FakeOAuthServer()) {
            ProviderSettings p = provider(oauth(srv, "client_credentials"), null, null);
            OAuthSources s = sources(store(), p);
            ProviderAuth a = auth(p, s, new ArrayList<>());
            assertFalse(a.canAuthenticate(user("bob")));
            assertThrows(LoginRequiredException.class, () -> bearer(a, "bob"));
            assertFalse(s.usesSharedCredential(SRC, user("u1")));
        }
    }

    @Test
    void sharedStateNoneThenExpired() throws Exception {
        try (FakeOAuthServer srv = new FakeOAuthServer()) {
            TokenStore store = store();
            ProviderSettings p = provider(oauth(srv, "device_code"), "gk", true);
            OAuthSources s = sources(store, p);
            assertEquals("none", s.sharedState(SRC));
            assertFalse(s.usesSharedCredential(SRC, user("u1"))); // no shared OAuth login: the global key is never the fallback
            ProviderAuth a = auth(p, s, new ArrayList<>());
            assertFalse(a.canAuthenticate(user("bob")));
            assertThrows(LoginRequiredException.class, () -> bearer(a, "bob"));
            store.put(null, SRC, token("x", null, 1));
            assertEquals("expired", s.sharedState(SRC));
        }
    }

    @Test
    void credentialUseReportsTheCallersId() throws Exception {
        try (FakeOAuthServer srv = new FakeOAuthServer()) {
            TokenStore store = store();
            ProviderSettings p = provider(oauth(srv, "device_code"), "gk", true);
            OAuthSources s = sources(store, p);
            store.put(null, SRC, token("shared", null, FAR));
            store.put("alice", SRC, token("alice-tok", null, FAR));
            List<String> seen = new ArrayList<>();
            ProviderAuth a = new ProviderAuth(p, s.resolver()).onCredential((u, k) -> seen.add(u + ":" + k));
            bearer(a, "alice");
            bearer(a, "bob");
            assertEquals(List.of("alice:user", "bob:shared"), seen);
        }
    }
}
