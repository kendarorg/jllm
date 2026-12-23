package org.kendar.llm.web;

import org.kendar.llm.web.commons.limits.RateLimits;

import org.kendar.llm.harness.settings.OAuthSettings;
import org.kendar.llm.web.users.FileSkillRepository;
import org.kendar.llm.web.users.FileUserRepository;
import org.kendar.llm.web.users.FileRoleRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.AgentHarnessBuilder;
import org.kendar.llm.harness.auth.FileTokenStore;
import org.kendar.llm.harness.auth.OAuthToken;
import org.kendar.llm.harness.auth.TokenCipher;
import org.kendar.llm.harness.auth.TokenStore;
import org.kendar.llm.harness.llm.ModelClient;
import org.kendar.llm.harness.llm.ModelRequest;
import org.kendar.llm.harness.llm.ModelResponse;
import org.kendar.llm.harness.session.InMemoryChatSessionStore;
import org.kendar.llm.harness.settings.HarnessSettings;
import org.kendar.llm.harness.settings.RestApiSettings;
import org.kendar.llm.web.commons.admin.AdminApi;
import org.kendar.llm.web.commons.admin.ToolCatalogView;
import org.kendar.llm.web.commons.auth.AuthApi;
import org.kendar.llm.web.commons.auth.CookieAuthentication;
import org.kendar.llm.web.commons.auth.LocalLoginThrottle;
import org.kendar.llm.web.commons.auth.LoginThrottle;
import org.kendar.llm.web.commons.auth.PasswordHasher;
import org.kendar.llm.web.auth.InMemoryLoginSessionRepository;
import org.kendar.llm.harness.identity.LoginSessionRepository;
import org.kendar.llm.web.commons.JllmProperties;
import org.kendar.llm.web.commons.OAuthApi;
import org.kendar.llm.web.spring.OAuthController;
import org.kendar.llm.web.commons.users.Permissions;
import org.kendar.llm.harness.identity.SkillRepository;
import org.kendar.llm.harness.identity.UserRepository;
import org.kendar.llm.web.commons.ChatApi;
import org.kendar.llm.web.commons.Gate;
import org.kendar.llm.web.commons.MaintenanceState;
import org.kendar.llm.web.spring.AdminController;
import org.kendar.llm.web.spring.AdminInterceptor;
import org.kendar.llm.web.spring.ApiExceptionAdvice;
import org.kendar.llm.web.spring.ApiInterceptor;
import org.kendar.llm.web.spring.AuthController;
import org.kendar.llm.web.spring.ChatController;
import org.kendar.llm.web.spring.MeController;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.handler.MappedInterceptor;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Per-user OAuth logins through the web: start, callback, list, logout, slash commands, user deletion. */
class OAuthWebTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String PUBLIC = "https://jllm.example.test";

    @TempDir
    Path root;

    private HttpServer server;
    private String base;
    private AgentHarness harness;
    private TokenStore store;
    private MockMvc mvc;
    private UserRepository users;
    private final org.kendar.llm.cluster.Cluster cluster = org.kendar.llm.cluster.Cluster.memory();
    private OAuthApi oauthApi;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/token", ex -> {
            byte[] b = "{\"access_token\":\"SECRET-ACCESS\",\"refresh_token\":\"SECRET-REFRESH\",\"expires_in\":3600}"
                    .getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.start();
        Files.createDirectories(root.resolve("users"));
        Files.createDirectories(root.resolve("permissions"));
        Files.writeString(root.resolve("permissions/reader.json"), "{\"tools\":[\"*\"],\"readOnly\":true}");
        for (String[] u : new String[][]{{"admin", "admin"}, {"rita", "reader"}, {"gus", "reader"}}) {
            Files.writeString(root.resolve("users/" + u[0] + ".json"),
                    "{\"name\":\"" + u[0] + "\",\"role\":\"" + u[1] + "\",\"credentials\":{}}");
        }
        Path spec = Files.writeString(root.resolve("crm.yaml"), """
                openapi: 3.0.0
                info: {title: t, version: "1"}
                servers: [{url: "http://127.0.0.1:9/api"}]
                paths:
                  /items:
                    get: {operationId: listItems}
                """);
        RestApiSettings crm = api("crm", spec, true);
        RestApiSettings shared = api("shared", spec, false);
        FileRoleRepository roleRepo = new FileRoleRepository(root.resolve("permissions"), MAPPER);
        users = new FileUserRepository(root.resolve("users"), MAPPER, roleRepo);
        Permissions permissions = new Permissions(roleRepo);
        SkillRepository skills = new FileSkillRepository(root);
        store = new FileTokenStore(root.resolve("tokens"),
                new TokenCipher(Base64.getDecoder().decode(TokenCipher.newKey()), null));
        harness = build(HarnessSettings.builder().restApis(List.of(crm, shared)).build(), store, permissions,
                skills);
        LoginSessionRepository sessions = new InMemoryLoginSessionRepository();
        CookieAuthentication auth = new CookieAuthentication(users, sessions);
        oauthApi = new OAuthApi(harness, props(PUBLIC), id -> true, org.kendar.llm.web.commons.admin.LiteLlmKeys.disabled(), cluster);
        oauthApi.check();
        OAuthController oauth = new OAuthController(oauthApi, auth);
        ToolCatalogView catalog = new ToolCatalogView(harness);
        Gate gate = new Gate(auth, auth, harness.sessions(), RateLimits.NONE, MaintenanceState.none());
        mvc = MockMvcBuilders.standaloneSetup(
                        new AuthController(new AuthApi(users, auth, sessions, new LocalLoginThrottle(),
                                new org.kendar.llm.web.commons.auth.OidcProperties(null, null),
                                java.time.Duration.ofDays(30), java.time.Clock.systemUTC(), org.kendar.llm.web.commons.admin.LiteLlmKeys.disabled(),
                                harness::runHooks),
                                org.kendar.llm.web.commons.ClientAddress.direct()),
                        new AdminController(new AdminApi(users, permissions, skills, sessions, harness, catalog,
                                new org.kendar.llm.web.commons.auth.RoleMappingSettings(
                                        org.kendar.llm.web.commons.auth.RoleMappingProperties.NONE, null, null), new LocalLoginThrottle(),
                                new org.kendar.llm.web.commons.admin.DockerHostSettings(null),
                                new org.kendar.llm.web.commons.admin.ImageSettings(null),
                                new org.kendar.llm.web.commons.admin.InstallationSettings(null),
                                new org.kendar.llm.harness.identity.UserLifecycle(),
                                org.kendar.llm.web.commons.users.SandboxBackend.of(harness), org.kendar.llm.web.commons.admin.LiteLlmKeys.disabled())),
                        new ChatController(new ChatApi(harness, MAPPER, auth, RateLimits.NONE), auth),
                        oauth)
                .setControllerAdvice(new ApiExceptionAdvice())
                .addInterceptors(new ApiInterceptor(gate, auth, MAPPER, false, true, null),
                        new MappedInterceptor(new String[]{"/api/admin/**"}, new AdminInterceptor(gate, auth, MAPPER)))
                .build();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private RestApiSettings api(String name, Path spec, boolean perUser) {
        return new RestApiSettings(name, null, null, spec.toString(), Map.of(), null, null, null, null,
                new OAuthSettings(null, null, base + "/authorize", base + "/token", null, "cid", null,
                        List.of("r"), null, perUser, null, null, null));
    }

    private AgentHarness build(HarnessSettings settings, TokenStore store, Permissions permissions,
                               SkillRepository skills) {
        return new AgentHarnessBuilder().modelClient(new ModelClient() {
                    @Override
                    public ModelResponse complete(ModelRequest request) {
                        throw new UnsupportedOperationException();
                    }

                    @Override
                    public String simpleComplete(String chatId, String system, String user, int maxTokens) {
                        return "";
                    }
                }).sessionStore(new InMemoryChatSessionStore()).objectMapper(MAPPER).withoutStandardTools()
                .settings(settings).tokenStore(store)
                .userPolicyResolver(permissions.resolver(users, skills))
                .principalDirectory(id -> users.find(id).map(u -> u.principal()).orElse(null))
                .build();
    }

    private static JllmProperties props(String publicUrl) {
        return new JllmProperties(null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, new JllmProperties.Web(publicUrl, null, null, null, null, null, null, null));
    }

    private Cookie signIn(String id) throws Exception {
        Cookie c = mvc.perform(post("/api/login").contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsString(Map.of("id", id, "password", PasswordHasher.defaultPassword(id)))))
                .andReturn().getResponse().getCookie(CookieAuthentication.COOKIE);
        assertNotNull(c);
        return c;
    }

    private static JsonNode json(ResultActions r) throws Exception {
        return MAPPER.readTree(r.andReturn().getResponse().getContentAsString());
    }

    private static Map<String, String> query(String url) {
        Map<String, String> q = new java.util.HashMap<>();
        for (String p : URI.create(url).getRawQuery().split("&")) {
            int i = p.indexOf('=');
            q.put(p.substring(0, i), java.net.URLDecoder.decode(p.substring(i + 1), StandardCharsets.UTF_8));
        }
        return q;
    }

    private Map<String, String> start(Cookie c) throws Exception {
        JsonNode r = json(mvc.perform(post("/api/oauth/api:crm/start").cookie(c)).andExpect(status().isOk()));
        return query(r.path("authorizeUrl").asText());
    }

    @Test
    void startNeedsASignedInUser() throws Exception {
        mvc.perform(post("/api/oauth/api:crm/start")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/oauth")).andExpect(status().isUnauthorized());
    }

    @Test
    void startWithAChatIdNeedsThatChatToBeTheCallers() throws Exception {
        String ritaChat = harness.sessions().create("t", "rita").chatId();
        Cookie rita = signIn("rita");
        Cookie gus = signIn("gus");
        mvc.perform(post("/api/oauth/api:crm/start").param("chatId", ritaChat).cookie(rita)).andExpect(status().isOk());
        mvc.perform(post("/api/oauth/api:crm/start").param("chatId", ritaChat).cookie(gus)).andExpect(status().isNotFound());
        mvc.perform(post("/api/oauth/api:crm/start").param("chatId", "nope").cookie(gus)).andExpect(status().isNotFound());
    }

    @Test
    void callbackStoresTheTokenForThatUserOnly() throws Exception {
        Cookie rita = signIn("rita");
        Map<String, String> q = start(rita);
        assertEquals(PUBLIC + "/oauth/callback", q.get("redirect_uri"));
        assertEquals("S256", q.get("code_challenge_method"));

        String page = mvc.perform(get("/oauth/callback").cookie(rita).param("state", q.get("state")).param("code", "c1"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertTrue(page.contains("Connected to api:crm"), page);
        assertFalse(page.contains("SECRET"));
        assertEquals("SECRET-ACCESS", store.get("rita", "api:crm").orElseThrow().access());
        assertTrue(store.get("gus", "api:crm").isEmpty());
        assertTrue(store.get(null, "api:crm").isEmpty());

        // single use
        mvc.perform(get("/oauth/callback").cookie(rita).param("state", q.get("state")).param("code", "c1"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void callbackRejectsUnknownStateAndAnotherUser() throws Exception {
        mvc.perform(get("/oauth/callback").param("state", "nope").param("code", "c")).andExpect(status().isBadRequest());
        Cookie rita = signIn("rita");
        Map<String, String> q = start(rita);
        mvc.perform(get("/oauth/callback").cookie(signIn("gus")).param("state", q.get("state")).param("code", "c"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/oauth/callback").param("state", q.get("state")).param("code", "c"))
                .andExpect(status().isBadRequest()); // consumed by the rejected attempt
        assertTrue(store.get("rita", "api:crm").isEmpty());
        assertTrue(store.get("gus", "api:crm").isEmpty());
    }

    @Test
    void listAndLogoutNeverShowTokens() throws Exception {
        Cookie rita = signIn("rita");
        store.put("rita", "api:crm", new OAuthToken("SECRET-ACCESS", "SECRET-REFRESH", 4_000_000_000L, null));
        String body = mvc.perform(get("/api/oauth").cookie(rita)).andExpect(status().isOk()).andReturn()
                .getResponse().getContentAsString();
        assertFalse(body.contains("SECRET"), body);
        JsonNode list = MAPPER.readTree(body).path("sources");
        assertEquals(1, list.size(), "the shared source is the admin's: " + body);
        assertTrue(list.get(0).path("connected").asBoolean());
        mvc.perform(delete("/api/oauth/api:crm").cookie(rita)).andExpect(status().isNoContent());
        assertTrue(store.get("rita", "api:crm").isEmpty());
        // the shared login is the admin's
        mvc.perform(post("/api/oauth/api:shared/start").cookie(rita)).andExpect(status().isForbidden());
        mvc.perform(delete("/api/oauth/api:shared").cookie(rita)).andExpect(status().isForbidden());
        assertEquals(2, json(mvc.perform(get("/api/oauth").cookie(signIn("admin")))).path("sources").size());
    }

    @Test
    void slashLoginOfAWebUserGoesThroughTheSameStart() {
        String chat = harness.sessions().create("t", "rita").chatId();
        var rita = org.kendar.llm.harness.commands.SlashCommands.Caller.web("rita", false);
        String out = harness.commands().execute(chat, "/login api:crm", rita).output();
        assertTrue(out.startsWith("Open this link to connect api:crm: " + base + "/authorize?"), out);
        assertTrue(out.contains(java.net.URLEncoder.encode(PUBLIC + "/oauth/callback", StandardCharsets.UTF_8)), out);
        assertTrue(harness.commands().execute(chat, "/login api:shared", rita).output().contains("administrator"));
        String list = harness.commands().execute(chat, "/login", rita).output();
        assertTrue(list.contains("api:crm: not connected (your own login)"), list);
        assertFalse(list.contains("api:shared"), list);
    }

    @Test
    void deletingAUserRemovesTheirTokens() throws Exception {
        store.put("gus", "api:crm", new OAuthToken("a", null, 0, null));
        mvc.perform(delete("/api/admin/users/gus").cookie(signIn("admin"))).andExpect(status().isNoContent());
        assertTrue(store.names("gus").isEmpty());
        assertFalse(Files.exists(((FileTokenStore) store).fileOf("gus")));
    }

    @Test
    void aRemovedUsersLoginStopsWithoutATokenAndTheClusterForgetsIt() throws Exception {
        Cookie rita = signIn("rita");
        Map<String, String> q = start(rita);
        cluster.counters().add("oauth:test:rita", 1, java.time.Duration.ofMinutes(1));
        assertEquals(2, cluster.expiring().keys("oauth:", 100).size(), "the pending login and its running slot");

        oauthApi.forgetUser("rita");
        long end = System.nanoTime() + 10_000_000_000L;
        while (!cluster.expiring().keys("oauth:", 100).isEmpty() && System.nanoTime() < end) Thread.sleep(20);
        assertEquals(List.of(), cluster.expiring().keys("oauth:", 100), "no handshake, slot or outcome left");
        assertEquals(0, cluster.counters().get("oauth:test:rita"));
        mvc.perform(get("/oauth/callback").cookie(rita).param("state", q.get("state")).param("code", "c1"))
                .andExpect(status().isBadRequest());
        assertTrue(store.get("rita", "api:crm").isEmpty(), "no token for a removed user");
        oauthApi.forgetUser("rita"); // idempotent
    }

    @Test
    void startupIsRefusedWithoutEncryptionOrPublicUrl() throws Exception {
        Path spec = root.resolve("crm.yaml");
        HarnessSettings settings = HarnessSettings.builder().restApis(List.of(api("crm", spec, true))).build();
        Permissions permissions = new Permissions(new FileRoleRepository(root.resolve("permissions"), MAPPER));
        SkillRepository skills = new FileSkillRepository(root);
        AgentHarness plain = build(settings, new FileTokenStore(root.resolve("plain")), permissions, skills);
        CookieAuthentication auth = new CookieAuthentication(users, new InMemoryLoginSessionRepository());
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> new OAuthApi(plain, props(PUBLIC), id -> true, org.kendar.llm.web.commons.admin.LiteLlmKeys.disabled(), org.kendar.llm.cluster.Cluster.memory()).check());
        assertTrue(e.getMessage().contains("JLLM_TOKEN_KEY"), e.getMessage());
        e = assertThrows(IllegalStateException.class, () -> new OAuthApi(harness, props(null), id -> true, org.kendar.llm.web.commons.admin.LiteLlmKeys.disabled(), org.kendar.llm.cluster.Cluster.memory()).check());
        assertTrue(e.getMessage().contains("public-url"), e.getMessage());
    }
}
