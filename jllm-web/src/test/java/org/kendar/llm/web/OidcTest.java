package org.kendar.llm.web;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.hooks.HookContext;
import org.kendar.llm.web.commons.auth.AuthApi;
import org.kendar.llm.web.commons.auth.CookieAuthentication;
import org.kendar.llm.web.commons.auth.OidcClient;
import org.kendar.llm.web.commons.auth.OidcApi;
import org.kendar.llm.web.spring.ApiExceptionAdvice;
import org.kendar.llm.web.spring.AuthController;
import org.kendar.llm.web.spring.OidcController;
import org.kendar.llm.web.commons.auth.OidcProperties;
import org.kendar.llm.harness.identity.User;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** OpenID Connect sign-in against an in-process identity provider. */
class OidcTest {

    private static final String CLIENT = "jllm";
    private static final String SECRET = "s3cret";

    @TempDir
    Path dir;

    private HttpServer server;
    private String issuer;
    private RSAKey key;
    private volatile String idToken;
    private final AtomicInteger jwksCalls = new AtomicInteger();
    private final List<Map<String, String>> tokenRequests = new ArrayList<>();
    private volatile JWKSet jwks;
    private volatile int tokenStatus = 200;
    private WebauthFixture f;
    private WebauthFixture.MutableClock clock;
    /** The role changes the sign-in raised to the hooks. */
    private final List<HookContext> events = new ArrayList<>();
    /** The {@code AUDIT} events (sign-in, sign-out) raised to the hooks. */
    private final List<HookContext> audits = new ArrayList<>();

    private org.kendar.llm.harness.hooks.HookResult raised(HookContext e) {
        (e.event() == org.kendar.llm.harness.hooks.HookEvent.AUDIT ? audits : events).add(e);
        return org.kendar.llm.harness.hooks.HookResult.allow();
    }
    private org.kendar.llm.web.commons.admin.LiteLlmKeys liteLlm = org.kendar.llm.web.commons.admin.LiteLlmKeys.disabled();

    @BeforeEach
    void start() throws Exception {
        key = new RSAKeyGenerator(2048).keyID("k1").generate();
        jwks = new JWKSet(key.toPublicJWK());
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        issuer = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/.well-known/openid-configuration", x -> reply(x, 200, WebauthFixture.MAPPER
                .writeValueAsString(Map.of("issuer", issuer, "authorization_endpoint", issuer + "/authorize",
                        "token_endpoint", issuer + "/token", "jwks_uri", issuer + "/jwks"))));
        server.createContext("/jwks", x -> {
            jwksCalls.incrementAndGet();
            reply(x, 200, jwks.toString());
        });
        server.createContext("/token", x -> {
            String body = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> form = new LinkedHashMap<>();
            for (String p : body.split("&")) {
                String[] kv = p.split("=", 2);
                form.put(kv[0], URLDecoder.decode(kv.length > 1 ? kv[1] : "", StandardCharsets.UTF_8));
            }
            tokenRequests.add(form);
            reply(x, tokenStatus, WebauthFixture.MAPPER.writeValueAsString(Map.of("id_token", String.valueOf(idToken))));
        });
        server.start();
        f = new WebauthFixture(dir);
        clock = f.clock;
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private static void reply(com.sun.net.httpserver.HttpExchange x, int status, String body) throws java.io.IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().add("Content-Type", "application/json");
        x.sendResponseHeaders(status, b.length);
        x.getResponseBody().write(b);
        x.close();
    }

    // ---- harness

    private OidcProperties props(String mode, boolean provision, List<String> domains) {
        return new OidcProperties(mode, new OidcProperties.Oidc("Company SSO", issuer, CLIENT, "env:IDP_SECRET",
                null, domains, provision, "reader", null, null));
    }

    private OidcApi lastApi;
    private final org.kendar.llm.web.commons.DisabledUsers disabled = org.kendar.llm.web.commons.DisabledUsers.none();

    private OidcProperties capped(Integer maxUsers, Integer expiresAfterDays) {
        return new OidcProperties("oidc", new OidcProperties.Oidc("Company SSO", issuer, CLIENT, "env:IDP_SECRET",
                null, List.of(), true, "reader", maxUsers, expiresAfterDays));
    }

    private MockMvc mvc(OidcProperties p) throws Exception {
        UnaryOperator<String> env = n -> "IDP_SECRET".equals(n) ? SECRET : null;
        OidcClient client = new OidcClient(p, "http://127.0.0.1:8080", env, WebauthFixture.MAPPER,
                java.net.http.HttpClient.newHttpClient(), clock);
        OidcApi c = new OidcApi(p, client, f.users, f.sessions, f.throttle, f.roleMapping, f.permissions, this::raised,
                java.time.Duration.ofDays(30), clock, liteLlm, org.kendar.llm.cluster.Cluster.memory("test", clock)).disabledUsers(disabled);
        lastApi = c;
        CookieAuthentication auth = new CookieAuthentication(f.users, f.sessions);
        return MockMvcBuilders.standaloneSetup(new OidcController(c, org.kendar.llm.web.commons.ClientAddress.direct()),
                new AuthController(new AuthApi(f.users, auth, f.sessions, f.throttle, p, java.time.Duration.ofDays(30), clock, liteLlm,
                        this::raised).disabledUsers(disabled),
                        org.kendar.llm.web.commons.ClientAddress.direct()))
                .setControllerAdvice(new ApiExceptionAdvice()).build();
    }

    private record Started(String state, String nonce, Cookie binding, String location) {
    }

    private Started begin(MockMvc mvc) throws Exception {
        f.throttle.reset("oidc:127.0.0.1"); // these tests refuse more than five sign-ins in a row
        MockHttpServletResponse r = mvc.perform(get("/auth/oidc/login")).andReturn().getResponse();
        assertEquals(302, r.getStatus());
        String loc = r.getHeader("Location");
        Map<String, String> q = query(loc);
        return new Started(q.get("state"), q.get("nonce"), r.getCookie(OidcApi.BINDING_COOKIE), loc);
    }

    private static Map<String, String> query(String url) {
        Map<String, String> q = new LinkedHashMap<>();
        for (String p : URI.create(url).getRawQuery().split("&")) {
            String[] kv = p.split("=", 2);
            q.put(kv[0], URLDecoder.decode(kv[1], StandardCharsets.UTF_8));
        }
        return q;
    }

    private MockHttpServletResponse callback(MockMvc mvc, String state, Cookie binding) throws Exception {
        var req = get("/auth/oidc/callback").param("code", "the-code");
        if (state != null) req = req.param("state", state);
        if (binding != null) req = req.cookie(binding);
        return mvc.perform(req).andReturn().getResponse();
    }

    private JWTClaimsSet.Builder claims(String nonce, String sub, String email) {
        Instant now = Instant.now();
        return new JWTClaimsSet.Builder().issuer(issuer).audience(CLIENT).subject(sub)
                .issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(300))).claim("nonce", nonce)
                .claim("email", email).claim("email_verified", true).claim("name", "Ann Example");
    }

    private String sign(JWTClaimsSet c) throws JOSEException {
        return sign(c, key, "k1");
    }

    private String sign(JWTClaimsSet c, RSAKey with, String kid) throws JOSEException {
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(kid).build(), c);
        jwt.sign(new RSASSASigner(with));
        return jwt.serialize();
    }

    private static String error(MockHttpServletResponse r) {
        String loc = r.getHeader("Location");
        return loc != null && loc.startsWith("/?authError=") ? loc.substring("/?authError=".length()) : null;
    }

    private String signInAs(MockMvc mvc, String sub, String email) throws Exception {
        Started s = begin(mvc);
        idToken = sign(claims(s.nonce(), sub, email).build());
        MockHttpServletResponse r = callback(mvc, s.state(), s.binding());
        assertNull(error(r), r.getHeader("Location"));
        assertEquals("/", r.getHeader("Location"));
        Cookie c = r.getCookie(CookieAuthentication.COOKIE);
        assertNotNull(c);
        return f.sessions.find(c.getValue()).orElseThrow();
    }

    // ---- tests

    @Test
    void preCreatedUserIsLinkedOnFirstLoginThenFoundBySubject() throws Exception {
        f.users.setEmail("rita", "Rita@Example.com");
        MockMvc mvc = mvc(props("both", false, List.of("example.com")));
        Started s = begin(mvc);
        assertTrue(s.location().startsWith(issuer + "/authorize?"));
        Map<String, String> q = query(s.location());
        assertEquals("code", q.get("response_type"));
        assertEquals("S256", q.get("code_challenge_method"));
        assertEquals(CLIENT, q.get("client_id"));
        assertEquals("http://127.0.0.1:8080/auth/oidc/callback", q.get("redirect_uri"));
        assertEquals("Lax", s.binding().getAttribute("SameSite"));
        assertTrue(s.binding().isHttpOnly());

        assertEquals("rita", signInAs(mvc, "sub-1", "rita@example.com"));
        User rita = f.users.find("rita").orElseThrow();
        assertEquals(issuer + "#sub-1", rita.externalId());
        assertEquals("reader", rita.role());
        assertFalse(rita.usesDefaultPassword());

        // the token request carried the secret, the code and the verifier of the challenge
        Map<String, String> t = tokenRequests.get(0);
        assertEquals(SECRET, t.get("client_secret"));
        assertEquals("the-code", t.get("code"));

        // second login: by issuer+sub, even with another email
        assertEquals("rita", signInAs(mvc, "sub-1", "other@elsewhere.org"));
    }

    @Test
    void anAdministratorIsNeverLinkedByEmail() throws Exception {
        f.users.setEmail("admin", "admin@example.com");
        MockMvc mvc = mvc(props("both", false, List.of("example.com")));

        Started s = begin(mvc);
        idToken = sign(claims(s.nonce(), "sub-evil", "admin@example.com").build());
        assertEquals("unknown_user", error(callback(mvc, s.state(), s.binding())),
                "an account at the provider with the admin's email must not become the admin");

        User admin = f.users.find("admin").orElseThrow();
        assertFalse(admin.external(), "still not linked");
        assertTrue(f.users.findByExternal(issuer, "sub-evil").isEmpty());
        assertTrue(f.users.exists("admin"));
    }

    @Test
    void anUnattendedRoleIsNeverLinkedByEmailEither() throws Exception {
        f.permissions.save(new org.kendar.llm.harness.identity.Role("batch", List.of(), false, "whitelist", true,
                Map.of(), Map.of()));
        f.users.create("bot", "Bot", "batch", null, "bot@example.com");
        MockMvc mvc = mvc(props("both", false, List.of("example.com")));

        Started s = begin(mvc);
        idToken = sign(claims(s.nonce(), "sub-bot", "bot@example.com").build());

        assertEquals("unknown_user", error(callback(mvc, s.state(), s.binding())));
        assertFalse(f.users.find("bot").orElseThrow().external());
    }

    @Test
    void anAdministratorLinkedByAnAdministratorSignsInThroughTheProvider() throws Exception {
        f.users.setExternalId("admin", issuer + "#sub-admin"); // an administrator does the linking
        MockMvc mvc = mvc(props("both", false, List.of("example.com")));

        assertEquals("admin", signInAs(mvc, "sub-admin", "whoever@example.com"));
    }

    @Test
    void anOrdinaryUserIsStillLinkedByEmail() throws Exception {
        f.users.setEmail("gus", "gus@example.com");
        MockMvc mvc = mvc(props("both", false, List.of("example.com")));

        assertEquals("gus", signInAs(mvc, "sub-gus", "gus@example.com"));
        assertEquals(issuer + "#sub-gus", f.users.find("gus").orElseThrow().externalId());
    }

    @Test
    void anOidcSessionHasTheAbsoluteLifetimeToo() throws Exception {
        f.users.setEmail("rita", "rita@example.com");
        MockMvc mvc = mvc(props("both", false, List.of("example.com")));
        Started s = begin(mvc);
        idToken = sign(claims(s.nonce(), "sub-1", "rita@example.com").build());
        Cookie c = callback(mvc, s.state(), s.binding()).getCookie(CookieAuthentication.COOKIE);

        assertNotNull(c);
        assertTrue(f.sessions.find(c.getValue()).isPresent());
        for (int d = 0; d < 29; d++) {
            clock.now = clock.now.plus(Duration.ofDays(1));
            assertTrue(f.sessions.find(c.getValue()).isPresent(), "day " + d);
        }
        clock.now = clock.now.plus(Duration.ofDays(2));
        assertTrue(f.sessions.find(c.getValue()).isEmpty(), "the 30 days are over");
    }

    @Test
    void autoProvisionCreatesUserWithDefaultRoleAndSuffixesCollisions() throws Exception {
        MockMvc mvc = mvc(props("oidc", true, List.of()));
        assertEquals("ann", signInAs(mvc, "s1", "ann@example.com"));
        User ann = f.users.find("ann").orElseThrow();
        assertEquals("reader", ann.role());
        assertEquals("Ann Example", ann.name());
        assertTrue(ann.passwordless());
        assertEquals("ann-2", signInAs(mvc, "s2", "ann@other.org"));
        assertEquals("ann-3", signInAs(mvc, "s3", "Ann@third.org"));
    }

    @Test
    void autoProvisionIsRefusedAboveTheUserCap() throws Exception {
        int existing = f.users.all().size();
        MockvcHolder h = new MockvcHolder(mvc(capped(existing + 1, null)));
        assertEquals("ann", signInAs(h.mvc, "s1", "ann@example.com")); // the last free place
        Started s = begin(h.mvc);
        idToken = sign(claims(s.nonce(), "s2", "bob@example.com").build());
        assertEquals("user_limit", error(callback(h.mvc, s.state(), s.binding())));
        assertTrue(f.users.find("bob").isEmpty());
        assertTrue(audits.stream().anyMatch(a -> a.input().path("action").asText().equals("auth.provision.refused")));
        // a user that exists still signs in at the cap
        assertEquals("ann", signInAs(h.mvc, "s1", "ann@example.com"));
        // no cap (0): provisioning goes on
        MockMvc open = mvc(capped(0, null));
        assertEquals("bob", signInAs(open, "s2", "bob@example.com"));
    }

    private record MockvcHolder(MockMvc mvc) {
    }

    @Test
    void autoProvisionedUsersGetTheDefaultExpiry() throws Exception {
        MockMvc mvc = mvc(capped(null, 7));
        assertEquals("ann", signInAs(mvc, "s1", "ann@example.com"));
        User ann = f.users.find("ann").orElseThrow();
        assertEquals(clock.instant().plus(java.time.Duration.ofDays(7)), ann.expiresAt());
        // not set by default, and not for an existing user
        MockMvc plain = mvc(capped(null, null));
        assertEquals("bob", signInAs(plain, "s2", "bob@example.com"));
        assertNull(f.users.find("bob").orElseThrow().expiresAt());
    }

    @Test
    void aDisabledUserCannotSignInThroughTheProviderOrWithAPassword() throws Exception {
        MockMvc mvc = mvc(capped(null, null));
        assertEquals("ann", signInAs(mvc, "s1", "ann@example.com"));
        disabled.disable("ann", "admin", "abuse");
        Started s = begin(mvc);
        idToken = sign(claims(s.nonce(), "s1", "ann@example.com").build());
        assertEquals("disabled", error(callback(mvc, s.state(), s.binding())));
        disabled.enable("ann");
        assertEquals("ann", signInAs(mvc, "s1", "ann@example.com"));

        // the password sign-in too: 403 with a clear message, no session
        MockMvc both = mvc(props("both", true, List.of()));
        String body = "{\"id\":\"rita\",\"password\":\"rita\"}";
        disabled.disable("rita", "admin", null);
        var denied = both.perform(post("/api/login").contentType("application/json").content(body)).andReturn().getResponse();
        assertEquals(403, denied.getStatus());
        assertTrue(denied.getContentAsString().contains("disabled"), denied.getContentAsString());
        assertNull(denied.getCookie(CookieAuthentication.COOKIE));
        disabled.enable("rita");
        assertEquals(200, both.perform(post("/api/login").contentType("application/json").content(body)).andReturn().getResponse().getStatus());
    }

    @Test
    void theAuthConfigCarriesTheAbuseContactAsALink() throws Exception {
        mvc(capped(null, null));
        lastApi.abuseContact("abuse@example.com");
        assertEquals("mailto:abuse@example.com", lastApi.config().get("abuseContact"));
        assertEquals("https://example.com/abuse", OidcApi.normalizeContact(" https://example.com/abuse "));
        assertNull(OidcApi.normalizeContact(" "));
        assertThrows(IllegalArgumentException.class, () -> OidcApi.normalizeContact("javascript:alert(1)"));
        assertThrows(IllegalArgumentException.class, () -> OidcApi.normalizeContact("a b@example.com"));
    }

    @Test
    void autoProvisionOffRefusesUnknownUser() throws Exception {
        MockMvc mvc = mvc(props("both", false, List.of()));
        Started s = begin(mvc);
        idToken = sign(claims(s.nonce(), "s9", "nobody@example.com").build());
        assertEquals("unknown_user", error(callback(mvc, s.state(), s.binding())));
        assertTrue(f.users.find("nobody").isEmpty());
    }

    @Test
    void tokenChecks() throws Exception {
        f.users.setEmail("rita", "rita@example.com");
        MockMvc mvc = mvc(props("both", true, List.of("example.com")));
        Instant now = Instant.now();
        Started s = begin(mvc);
        String nonce = s.nonce();

        // wrong nonce
        idToken = sign(claims("not-it", "sub-x", "rita@example.com").build());
        assertEquals("invalid_token", error(callback(mvc, s.state(), s.binding())));

        s = begin(mvc);
        idToken = sign(claims(s.nonce(), "sub-x", "rita@example.com").issuer("http://evil").build());
        assertEquals("invalid_token", error(callback(mvc, s.state(), s.binding())));

        s = begin(mvc);
        idToken = sign(claims(s.nonce(), "sub-x", "rita@example.com").audience("someone-else").build());
        assertEquals("invalid_token", error(callback(mvc, s.state(), s.binding())));

        s = begin(mvc);
        idToken = sign(claims(s.nonce(), "sub-x", "rita@example.com")
                .expirationTime(Date.from(now.minusSeconds(3600))).build());
        assertEquals("invalid_token", error(callback(mvc, s.state(), s.binding())));

        // signed by a key the provider does not publish
        s = begin(mvc);
        RSAKey rogue = new RSAKeyGenerator(2048).keyID("k1").generate();
        idToken = sign(claims(s.nonce(), "sub-x", "rita@example.com").build(), rogue, "k1");
        assertEquals("invalid_token", error(callback(mvc, s.state(), s.binding())));

        // alg=none
        s = begin(mvc);
        idToken = new PlainJWT(claims(s.nonce(), "sub-x", "rita@example.com").build()).serialize();
        assertEquals("invalid_token", error(callback(mvc, s.state(), s.binding())));

        // alg=HS256 with the public key material as secret
        s = begin(mvc);
        SignedJWT hs = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.HS256).keyID("k1").build(),
                claims(s.nonce(), "sub-x", "rita@example.com").build());
        hs.sign(new MACSigner(new byte[32]));
        idToken = hs.serialize();
        assertEquals("invalid_token", error(callback(mvc, s.state(), s.binding())));

        // token endpoint error
        s = begin(mvc);
        idToken = sign(claims(s.nonce(), "sub-x", "rita@example.com").build());
        tokenStatus = 400;
        assertEquals("invalid_token", error(callback(mvc, s.state(), s.binding())));
        tokenStatus = 200;

        assertNotNull(nonce);
        assertTrue(f.users.findByExternal(issuer, "sub-x").isEmpty());
        assertNull(f.users.find("rita").orElseThrow().externalId());
    }

    @Test
    void emailAndDomainChecks() throws Exception {
        f.users.setEmail("rita", "rita@example.com");
        MockMvc mvc = mvc(props("both", true, List.of("example.com")));
        Started s = begin(mvc);
        idToken = sign(claims(s.nonce(), "sub-x", "rita@example.com").claim("email_verified", false).build());
        assertEquals("email_not_verified", error(callback(mvc, s.state(), s.binding())));

        s = begin(mvc);
        idToken = sign(claims(s.nonce(), "sub-x", "rita@evil.org").build());
        assertEquals("domain_not_allowed", error(callback(mvc, s.state(), s.binding())));
        assertNull(f.users.find("rita").orElseThrow().externalId());
    }

    @Test
    void stateIsSingleUseBoundAndExpires() throws Exception {
        f.users.setEmail("rita", "rita@example.com");
        MockMvc mvc = mvc(props("both", false, List.of()));

        // replay
        Started s = begin(mvc);
        idToken = sign(claims(s.nonce(), "sub-1", "rita@example.com").build());
        assertNull(error(callback(mvc, s.state(), s.binding())));
        assertEquals("expired", error(callback(mvc, s.state(), s.binding())));

        // missing binding cookie, and the state is spent
        s = begin(mvc);
        idToken = sign(claims(s.nonce(), "sub-2", "rita@example.com").build());
        assertEquals("denied", error(callback(mvc, s.state(), null)));
        assertEquals("expired", error(callback(mvc, s.state(), s.binding())));

        // binding of another login
        Started a = begin(mvc);
        Started b = begin(mvc);
        assertEquals("denied", error(callback(mvc, a.state(), b.binding())));

        // unknown state
        assertEquals("expired", error(callback(mvc, "made-up", a.binding())));
        assertEquals("expired", error(callback(mvc, null, a.binding())));

        // expired
        Started late = begin(mvc);
        clock.now = clock.now.plus(Duration.ofMinutes(11));
        assertEquals("expired", error(callback(mvc, late.state(), late.binding())));
    }

    @Test
    void tooManyRefusedCallbacksLockTheAddress() throws Exception {
        MockMvc mvc = mvc(props("both", false, List.of()));
        for (int i = 0; i < org.kendar.llm.web.commons.auth.LoginThrottle.ADDRESS_MAX_ATTEMPTS; i++) {
            assertEquals("expired", error(callback(mvc, "bad" + i, null)));
        }
        assertEquals(429, mvc.perform(get("/auth/oidc/login")).andReturn().getResponse().getStatus());
        assertEquals("denied", error(callback(mvc, "bad", null)));
    }

    @Test
    void providerErrorIsRefusedWithoutEchoingIt() throws Exception {
        MockMvc mvc = mvc(props("both", false, List.of()));
        Started s = begin(mvc);
        MockHttpServletResponse r = mvc.perform(get("/auth/oidc/callback").param("error", "<script>x</script>")
                .param("state", s.state()).cookie(s.binding())).andReturn().getResponse();
        assertEquals("/?authError=denied", r.getHeader("Location"));
    }

    @Test
    void unknownKeyIdRefreshesTheKeySetOnce() throws Exception {
        f.users.setEmail("rita", "rita@example.com");
        MockMvc mvc = mvc(props("both", false, List.of()));
        assertEquals("rita", signInAs(mvc, "sub-1", "rita@example.com"));
        assertEquals(1, jwksCalls.get());

        RSAKey next = new RSAKeyGenerator(2048).keyID("k2").generate();
        jwks = new JWKSet(next.toPublicJWK());
        Started s = begin(mvc);
        idToken = sign(claims(s.nonce(), "sub-1", "rita@example.com").build(), next, "k2");
        assertNull(error(callback(mvc, s.state(), s.binding())));
        assertEquals(2, jwksCalls.get());
    }

    @Test
    void passwordlessUserCannotUsePasswordLogin() throws Exception {
        MockMvc mvc = mvc(props("both", true, List.of()));
        signInAs(mvc, "s1", "ann@example.com");
        User ann = f.users.find("ann").orElseThrow();
        assertFalse(ann.usesDefaultPassword());
        f.mvc.perform(post("/api/login").contentType("application/json").content("{\"id\":\"ann\",\"password\":\"ann\"}"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isUnauthorized());
        var me = AuthApi.visible(ann);
        assertEquals(false, me.get("defaultPassword"));
        assertEquals("oidc", me.get("source"));
    }

    @Test
    void modesGateTheEndpoints() throws Exception {
        MockMvc password = mvc(props("password", false, List.of()));
        password.perform(get("/auth/oidc/login")).andExpect(
                org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isNotFound());
        password.perform(get("/auth/oidc/callback")).andExpect(
                org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isNotFound());
        assertEquals("{\"password\":true}", password.perform(get("/api/auth/config")).andReturn().getResponse()
                .getContentAsString());

        MockMvc oidc = mvc(props("oidc", false, List.of()));
        oidc.perform(post("/api/login").contentType("application/json").content("{\"id\":\"rita\",\"password\":\"rita\"}"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isNotFound());
        var cfg = WebauthFixture.MAPPER.readTree(oidc.perform(get("/api/auth/config")).andReturn().getResponse()
                .getContentAsString());
        assertFalse(cfg.path("password").asBoolean());
        assertEquals("Company SSO", cfg.path("oidc").path("name").asText());
        assertEquals("/auth/oidc/login", cfg.path("oidc").path("loginUrl").asText());
        assertFalse(cfg.toString().contains(issuer));
        assertFalse(cfg.toString().contains(SECRET));

        MockMvc both = mvc(props("both", false, List.of()));
        assertEquals(302, both.perform(get("/auth/oidc/login")).andReturn().getResponse().getStatus());
        both.perform(post("/api/login").contentType("application/json").content("{\"id\":\"rita\",\"password\":\"rita\"}"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk());
        assertTrue(WebauthFixture.MAPPER.readTree(both.perform(get("/api/auth/config")).andReturn().getResponse()
                .getContentAsString()).path("password").asBoolean());
    }

    @Test
    void theSignInWorksUnderAContextPath() throws Exception {
        try (var c = RealHttpApp.start(dir.resolve("app"), "w", "--server.servlet.context-path=/jllm",
                "--jllm.web.public-url=http://127.0.0.1:8080/jllm", "--jllm.auth.mode=both", "--jllm.auth.oidc.issuer=" + issuer,
                "--jllm.auth.oidc.client-id=" + CLIENT, "--jllm.auth.oidc.client-secret=env:PATH", // any variable that is set
                "--jllm.auth.oidc.auto-provision=true", "--jllm.auth.oidc.default-role=guest")) {
            RealHttpApp.Client browser = new RealHttpApp.Client(c);
            String login = RealHttpApp.JSON.readTree(browser.send("GET", "/api/auth/config", null).body()).at("/oidc/loginUrl").asText();
            Map<String, String> q = query(browser.send("GET", login, null).headers().firstValue("Location").orElseThrow());
            assertEquals("http://127.0.0.1:8080/jllm/auth/oidc/callback", q.get("redirect_uri"));
            idToken = sign(claims(q.get("nonce"), "sub-1", "ann@example.com").build());
            String back = "/auth/oidc/callback?code=the-code&state=" + q.get("state");
            // the cookie that binds the state came back with the call, and the answer leads to the web UI
            assertEquals("/jllm/", browser.send("GET", back, null).headers().firstValue("Location").orElseThrow());
            assertEquals("ann", RealHttpApp.JSON.readTree(browser.send("GET", "/api/me", null).body()).path("id").asText());
            assertEquals("/jllm/?authError=expired", browser.send("GET", back, null).headers().firstValue("Location").orElseThrow());
        }
    }

    @Test
    void startupValidationNamesTheKey() {
        UnaryOperator<String> noEnv = n -> null;
        UnaryOperator<String> env = n -> "x";
        java.util.function.Predicate<String> roles = r -> r.equals("reader");
        OidcProperties.Oidc ok = new OidcProperties.Oidc("n", "https://idp", "id", "env:S", null, null, false, null, null, null);

        new OidcProperties("password", null).validate(null, noEnv, roles);
        new OidcProperties("both", ok).validate("https://jllm", env, roles);
        assertTrue(msg(new OidcProperties("both", ok), null, env, roles).contains("jllm.web.public-url"));
        assertTrue(msg(new OidcProperties("both", new OidcProperties.Oidc("n", null, "id", "env:S", null, null, false,
                null, null, null)), "https://j", env, roles).contains("jllm.auth.oidc.issuer"));
        assertTrue(msg(new OidcProperties("oidc", new OidcProperties.Oidc("n", "https://idp", " ", "env:S", null, null,
                false, null, null, null)), "https://j", env, roles).contains("jllm.auth.oidc.client-id"));
        assertTrue(msg(new OidcProperties("oidc", ok), "https://j", noEnv, roles).contains("jllm.auth.oidc.client-secret"));
        assertTrue(msg(new OidcProperties("oidc", new OidcProperties.Oidc("n", "https://idp", "id", "literal", null,
                null, false, null, null, null)), "https://j", env, roles).contains("jllm.auth.oidc.client-secret"));
        assertTrue(msg(new OidcProperties("oidc", new OidcProperties.Oidc("n", "https://idp", "id", "env:S", null, null,
                true, " ", null, null)), "https://j", env, roles).contains("jllm.auth.oidc.default-role"));
        assertTrue(msg(new OidcProperties("oidc", new OidcProperties.Oidc("n", "https://idp", "id", "env:S", null, null,
                true, "nope", null, null)), "https://j", env, roles).contains("jllm.auth.oidc.default-role"));
        assertTrue(msg(new OidcProperties("sideways", ok), "https://j", env, roles).contains("jllm.auth.mode"));
    }

    private static String msg(OidcProperties p, String url, UnaryOperator<String> env,
                              java.util.function.Predicate<String> roles) {
        return assertThrows(IllegalStateException.class, () -> p.validate(url, env, roles)).getMessage();
    }

    @Test
    void discoveryRefusesPlainHttpToARemoteHost() {
        OidcProperties p = new OidcProperties("oidc", new OidcProperties.Oidc("n", "http://idp.example.com", "id",
                "env:S", null, null, false, null, null, null));
        OidcClient c = new OidcClient(p, "https://j", n -> "x", WebauthFixture.MAPPER);
        assertTrue(assertThrows(java.io.IOException.class, c::discover).getMessage().contains("https"));
    }

    // ---- role mapping

    /** Signs in with extra claims; the callback's answer. */
    private MockHttpServletResponse signInWith(MockMvc mvc, String sub, String email,
                                               UnaryOperator<JWTClaimsSet.Builder> extra) throws Exception {
        Started s = begin(mvc);
        idToken = sign(extra.apply(claims(s.nonce(), sub, email)).build());
        return callback(mvc, s.state(), s.binding());
    }

    private MockHttpServletResponse signInWithGroups(MockMvc mvc, String sub, String email, Object groups)
            throws Exception {
        return signInWith(mvc, sub, email, b -> b.claim("groups", groups));
    }

    /** The user of the session the answer opened. */
    private String userOf(MockHttpServletResponse r) {
        assertNull(error(r), r.getHeader("Location"));
        Cookie c = r.getCookie(CookieAuthentication.COOKIE);
        assertNotNull(c);
        return f.sessions.find(c.getValue()).orElseThrow();
    }

    private void mapping(String json) throws Exception {
        f.roleMapping.put(WebauthFixture.MAPPER.readTree(json));
    }

    private void idp(String role, String json) throws Exception {
        org.kendar.llm.harness.identity.Role r = f.permissions.role(role).orElseThrow();
        f.permissions.save(r.withSetting("idp", WebauthFixture.MAPPER.readTree(json)));
    }

    private String roleOf(String user) {
        return f.users.find(user).orElseThrow().role();
    }

    @Test
    void signInAndSignOutAreAuditedWithoutPasswords() throws Exception {
        MockMvc both = mvc(props("both", true, List.of()));
        both.perform(post("/api/login").contentType("application/json")
                        .content("{\"id\":\"rita\",\"password\":\"Wrong-Secret-1\"}"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isUnauthorized());
        both.perform(post("/api/login").contentType("application/json")
                        .content("{\"id\":\"Typed-Password-2\",\"password\":\"x\"}"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isUnauthorized());
        Cookie session = both.perform(post("/api/login").contentType("application/json")
                        .content("{\"id\":\"rita\",\"password\":\"rita\"}"))
                .andReturn().getResponse().getCookie(CookieAuthentication.COOKIE);
        both.perform(post("/api/logout").cookie(session));
        assertEquals("ann", signInAs(both, "s1", "ann@example.com"));

        List<String> got = audits.stream().map(e -> e.input().path("action").asText() + " "
                + e.input().path("actor").asText() + " " + e.input().path("target").asText(null)).toList();
        assertEquals(List.of("auth.signin.failed anonymous rita", "auth.signin.failed anonymous null",
                "auth.signin rita rita", "auth.signout rita rita", "auth.signin ann ann"), got);
        assertTrue(audits.get(4).input().path("detail").asText().startsWith("oidc"));
        String all = audits.stream().map(e -> e.input().toString()).toList().toString();
        assertFalse(all.contains("Wrong-Secret-1"));
        assertFalse(all.contains("Typed-Password-2"), "an unknown login is not recorded: it may be a password");
    }

    /** rita (no password of her own) linked to {@code sub-r} with the mapping off; the events cleared. */
    private MockMvc ritaLinked(boolean provision) throws Exception {
        f.users.setEmail("rita", "rita@example.com");
        MockMvc mvc = mvc(props("both", provision, List.of()));
        assertEquals("rita", signInAs(mvc, "sub-r", "rita@example.com"));
        assertTrue(f.users.find("rita").orElseThrow().passwordless());
        events.clear();
        return mvc;
    }

    @Test
    void mappingOffChangesNothing() throws Exception {
        idp("guest", "{\"groups\":[\"eng\"],\"priority\":1}");
        MockMvc mvc = ritaLinked(true);
        f.users.setRole("rita", "guest");
        assertEquals("rita", userOf(signInWithGroups(mvc, "sub-r", "rita@example.com", List.of("staff"))));
        assertEquals("guest", roleOf("rita")); // not reset to the default role
        assertEquals("ann", userOf(signInWithGroups(mvc, "s1", "ann@example.com", List.of("eng"))));
        assertEquals("reader", roleOf("ann")); // the default role: the idp setting is inert
        assertTrue(events.isEmpty());
        // nor is the session limited
        mapping("{\"maxAge\":\"1h\"}");
        String token = signInWithGroups(mvc, "sub-r", "rita@example.com", List.of())
                .getCookie(CookieAuthentication.COOKIE).getValue();
        clock.now = clock.now.plus(Duration.ofHours(2));
        assertEquals("rita", f.sessions.find(token).orElseThrow());
    }

    @Test
    void provisioningUsesTheMappedRoleAndRaisesTheEvent() throws Exception {
        mapping("{\"enabled\":true}");
        idp("guest", "{\"groups\":[\"team-*\"],\"priority\":5}");
        MockMvc mvc = mvc(props("oidc", true, List.of()));
        assertEquals("ann", userOf(signInWithGroups(mvc, "s1", "ann@example.com", List.of("other", "team-a"))));
        assertEquals("guest", roleOf("ann"));
        assertEquals(1, events.size());
        HookContext e = events.get(0);
        assertEquals(org.kendar.llm.harness.hooks.HookEvent.ROLE_CHANGED, e.event());
        assertEquals("ann", e.input().path("user").asText());
        assertTrue(e.input().path("from").isNull());
        assertEquals("guest", e.input().path("to").asText());
        assertEquals("team-a", e.input().path("group").asText());
        // no match: the default role
        assertEquals("bob", userOf(signInWithGroups(mvc, "s2", "bob@example.com", List.of("nothing"))));
        assertEquals("reader", roleOf("bob"));
    }

    @Test
    void existingUserIsPromotedAndDemotedWithAnAuditEvent() throws Exception {
        MockMvc mvc = ritaLinked(false);
        mapping("{\"enabled\":true,\"onNoMatch\":\"keep\"}");
        idp("guest", "{\"groups\":[\"eng\"],\"priority\":10}");
        idp("reader", "{\"groups\":[\"staff\"],\"priority\":20}");
        userOf(signInWithGroups(mvc, "sub-r", "rita@example.com", List.of("staff")));
        assertEquals("reader", roleOf("rita"));
        assertTrue(events.isEmpty()); // no change, no event
        userOf(signInWithGroups(mvc, "sub-r", "rita@example.com", List.of("staff", "eng")));
        assertEquals("guest", roleOf("rita")); // the lower priority wins
        assertEquals(1, events.size());
        assertEquals("reader", events.get(0).input().path("from").asText());
        assertEquals("guest", events.get(0).input().path("to").asText());
        assertEquals("eng", events.get(0).input().path("group").asText());
        userOf(signInWithGroups(mvc, "sub-r", "rita@example.com", List.of("staff")));
        assertEquals("reader", roleOf("rita"));
        assertEquals(2, events.size());
    }

    @Test
    void noMatchFollowsOnNoMatch() throws Exception {
        MockMvc mvc = ritaLinked(true);
        idp("reader", "{\"groups\":[\"staff\"]}");
        f.users.setRole("rita", "guest"); // set by an admin

        mapping("{\"enabled\":true,\"onNoMatch\":\"keep\"}");
        userOf(signInWithGroups(mvc, "sub-r", "rita@example.com", List.of("nothing")));
        assertEquals("guest", roleOf("rita")); // the admin-set role survives without a match
        userOf(signInWithGroups(mvc, "sub-r", "rita@example.com", List.of("staff")));
        assertEquals("reader", roleOf("rita")); // and is overwritten by a match

        f.users.setRole("rita", "guest");
        mapping("{\"onNoMatch\":\"default\"}");
        userOf(signInWithGroups(mvc, "sub-r", "rita@example.com", List.of("nothing")));
        assertEquals("reader", roleOf("rita")); // overwritten by the default role

        f.users.setRole("rita", "guest");
        mapping("{\"onNoMatch\":\"refuse\"}");
        MockHttpServletResponse r = signInWithGroups(mvc, "sub-r", "rita@example.com", List.of("nothing"));
        assertEquals("no_role", error(r));
        Cookie none = r.getCookie(CookieAuthentication.COOKIE);
        assertTrue(none == null || none.getValue().isEmpty());
        assertEquals("guest", roleOf("rita"));
        // a new user is not created
        assertEquals("no_role", error(signInWithGroups(mvc, "s9", "zed@example.com", List.of("nothing"))));
        assertTrue(f.users.find("zed").isEmpty());
    }

    @Test
    void adminNeedsAllowAdminAndTheLastAdminIsKept() throws Exception {
        MockMvc mvc = ritaLinked(false);
        idp("admin", "{\"groups\":[\"ops\"],\"priority\":1}");
        idp("guest", "{\"groups\":[\"ops\"],\"priority\":50}");
        mapping("{\"enabled\":true,\"onNoMatch\":\"keep\"}");
        userOf(signInWithGroups(mvc, "sub-r", "rita@example.com", List.of("ops")));
        assertEquals("guest", roleOf("rita")); // admin skipped, the next match wins

        mapping("{\"allowAdmin\":true}");
        userOf(signInWithGroups(mvc, "sub-r", "rita@example.com", List.of("ops")));
        assertEquals("admin", roleOf("rita"));

        f.users.setRole("admin", "reader"); // rita is now the only admin
        mapping("{\"onNoMatch\":\"default\"}");
        userOf(signInWithGroups(mvc, "sub-r", "rita@example.com", List.of()));
        assertEquals("admin", roleOf("rita")); // not demoted
    }

    @Test
    void linkedUserWithAPasswordIsMappedOnProviderSignInOnly() throws Exception {
        String pass = "A-long-pass-phrase-1";
        f.users.setPassword("rita", org.kendar.llm.web.commons.auth.PasswordHasher.hash(pass));
        f.users.setEmail("rita", "rita@example.com");
        idp("guest", "{\"groups\":[\"eng\"]}");
        mapping("{\"enabled\":true,\"onNoMatch\":\"refuse\"}");
        MockMvc mvc = mvc(props("both", false, List.of()));
        assertEquals("rita", userOf(signInWithGroups(mvc, "sub-r", "rita@example.com", List.of("eng"))));
        assertFalse(f.users.find("rita").orElseThrow().passwordless());
        assertEquals("guest", roleOf("rita")); // mapped, password or not
        assertEquals(1, events.size());
        assertEquals("reader", events.get(0).input().path("from").asText());

        f.users.setRole("rita", "reader"); // set by an admin
        events.clear();
        f.signIn("rita", pass); // a password sign-in never runs the mapping
        assertEquals("reader", roleOf("rita"));
        assertTrue(events.isEmpty());

        // a provider sign-in without a match is refused, password or not
        assertEquals("no_role", error(signInWithGroups(mvc, "sub-r", "rita@example.com", List.of())));
        assertEquals("reader", roleOf("rita"));
    }

    @Test
    void lastAdminWithAPasswordIsNotDemotedThroughTheProvider() throws Exception {
        String pass = "A-long-pass-phrase-1";
        f.users.setPassword("admin", org.kendar.llm.web.commons.auth.PasswordHasher.hash(pass));
        f.users.setEmail("admin", "admin@example.com");
        f.users.setExternalId("admin", issuer + "#sub-a"); // an administrator is linked by an administrator, never by email
        idp("guest", "{\"groups\":[\"eng\"]}");
        mapping("{\"enabled\":true}");
        MockMvc mvc = mvc(props("both", false, List.of()));
        assertEquals("admin", userOf(signInWithGroups(mvc, "sub-a", "admin@example.com", List.of("eng"))));
        assertEquals("admin", roleOf("admin")); // the last admin keeps the role
        assertTrue(events.isEmpty());
        f.signIn("admin", pass);
        assertEquals("admin", roleOf("admin"));
    }

    @Test
    void unusableClaimsApplyOnNoMatch() throws Exception {
        MockMvc mvc = ritaLinked(false);
        idp("guest", "{\"groups\":[\"eng\"]}");
        mapping("{\"enabled\":true,\"onNoMatch\":\"refuse\"}");
        // missing
        assertEquals("no_role", error(signInWith(mvc, "sub-r", "rita@example.com", b -> b)));
        // oversized: more than 200 groups, or a group over 256 characters, even with a matching one
        List<String> many = new ArrayList<>(List.of("eng"));
        for (int i = 0; i < 200; i++) many.add("g" + i);
        assertEquals("no_role", error(signInWithGroups(mvc, "sub-r", "rita@example.com", many)));
        assertEquals("no_role", error(signInWithGroups(mvc, "sub-r", "rita@example.com",
                List.of("eng", "x".repeat(257)))));
        // Entra ID overage: no groups, a pointer to Graph that is never followed
        assertEquals("no_role", error(signInWith(mvc, "sub-r", "rita@example.com", b -> b
                .claim("_claim_names", Map.of("groups", "src1"))
                .claim("_claim_sources", Map.of("src1", Map.of("endpoint", "https://graph.example/x"))))));
        assertEquals("reader", roleOf("rita"));
        // a usable claim still works
        userOf(signInWithGroups(mvc, "sub-r", "rita@example.com", List.of("eng")));
        assertEquals("guest", roleOf("rita"));
    }

    @Test
    void claimFromAnotherIssuerIsRefused() throws Exception {
        MockMvc mvc = ritaLinked(false);
        idp("guest", "{\"groups\":[\"eng\"]}");
        mapping("{\"enabled\":true}");
        assertEquals("invalid_token", error(signInWith(mvc, "sub-r", "rita@example.com",
                b -> b.issuer("http://evil").claim("groups", List.of("eng")))));
        assertEquals("reader", roleOf("rita"));
        assertTrue(events.isEmpty());
    }

    @Test
    void stringAndDottedClaims() throws Exception {
        MockMvc mvc = ritaLinked(false);
        idp("guest", "{\"groups\":[\"eng\"]}");
        mapping("{\"enabled\":true,\"onNoMatch\":\"default\"}");
        userOf(signInWithGroups(mvc, "sub-r", "rita@example.com", "staff, eng"));
        assertEquals("guest", roleOf("rita"));
        mapping("{\"claim\":\"realm_access.roles\"}");
        userOf(signInWithGroups(mvc, "sub-r", "rita@example.com", List.of("eng"))); // groups no longer read
        assertEquals("reader", roleOf("rita"));
        userOf(signInWith(mvc, "sub-r", "rita@example.com",
                b -> b.claim("realm_access", Map.of("roles", List.of("eng")))));
        assertEquals("guest", roleOf("rita"));
    }

    @Test
    void maxAgeForcesANewSignIn() throws Exception {
        MockMvc mvc = ritaLinked(false);
        mapping("{\"enabled\":true,\"onNoMatch\":\"keep\",\"maxAge\":\"1h\"}");
        MockHttpServletResponse r = signInWithGroups(mvc, "sub-r", "rita@example.com", List.of());
        String token = r.getCookie(CookieAuthentication.COOKIE).getValue();
        clock.now = clock.now.plus(Duration.ofMinutes(50));
        assertEquals("rita", f.sessions.find(token).orElseThrow()); // used: it slides, but not past the hour
        clock.now = clock.now.plus(Duration.ofMinutes(11));
        assertTrue(f.sessions.find(token).isEmpty());
        // a password sign-in has no such limit
        Cookie local = f.signIn("gus");
        clock.now = clock.now.plus(Duration.ofHours(5));
        assertEquals("gus", f.sessions.find(local.getValue()).orElseThrow());
    }

    private LiteLlmWebTest.FakeProvisioner liteLlmOn() {
        f.harness.reloadProviders(List.of(new org.kendar.llm.harness.llm.ProviderSettings("litellm", "litellm",
                "http://127.0.0.1:9/v1", null, "m", null, 0, 1, null, null, null, null, null, null, null, null, null, "token",
                null, null, null, null, null, null, null, true, null)), null);
        for (String u : List.of("rita", "ann", "bob")) f.harness.auth().tokenStore().remove(u, "provider:litellm");
        var prov = new LiteLlmWebTest.FakeProvisioner();
        liteLlm = new org.kendar.llm.web.commons.admin.LiteLlmKeys(f.harness, f.users, f.permissions, prov,
                u -> java.util.Optional.empty(), org.kendar.llm.harness.llm.LiteLlmLimits.NONE,
                java.time.Clock.systemUTC(), Runnable::run, org.kendar.llm.cluster.Cluster.memory());
        return prov;
    }

    @Test
    void aNewOidcUserGetsAKeyAndAFailingProxyDoesNotBreakTheSignIn() throws Exception {
        var prov = liteLlmOn();
        MockMvc mvc = mvc(props("oidc", true, List.of()));
        assertEquals("ann", signInAs(mvc, "s1", "ann@example.com"));
        assertEquals(List.of("create ann reader"), prov.calls);
        assertEquals(prov.keyByUser.get("ann"), f.harness.auth().tokenStore().get("ann", "provider:litellm")
                .orElseThrow().access());
        prov.failCreate = true;
        assertEquals("bob", signInAs(mvc, "s2", "bob@example.com"));
        assertTrue(f.harness.auth().tokenStore().get("bob", "provider:litellm").isEmpty());
        assertTrue(f.audit.contains("litellm.sync.failed system bob"), f.audit.toString());
    }

    @Test
    void anExistingOidcUserWithoutAKeyGetsOneAndAMappedRoleChangeUpdatesIt() throws Exception {
        var prov = liteLlmOn();
        MockMvc mvc = ritaLinked(false);
        mapping("{\"enabled\":true,\"onNoMatch\":\"keep\"}");
        idp("guest", "{\"groups\":[\"eng\"],\"priority\":10}");
        userOf(signInWithGroups(mvc, "sub-r", "rita@example.com", List.of("staff")));
        assertEquals(List.of("create rita reader"), prov.calls, "an existing user without a key gets one");
        userOf(signInWithGroups(mvc, "sub-r", "rita@example.com", List.of("eng")));
        assertEquals("guest", roleOf("rita"));
        assertEquals(List.of("create rita reader", "update rita"), prov.calls);
    }
}
