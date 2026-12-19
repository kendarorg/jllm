package org.kendar.llm.harness.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.AgentHarnessBuilder;
import org.kendar.llm.harness.agent.AgentEvent;
import org.kendar.llm.harness.llm.AuthSource;
import org.kendar.llm.harness.llm.FallbackModelClient;
import org.kendar.llm.harness.llm.LlmSettings;
import org.kendar.llm.harness.llm.ModelClient;
import org.kendar.llm.harness.llm.ModelException;
import org.kendar.llm.harness.llm.OpenAiCompatModelClient;
import org.kendar.llm.harness.llm.ProviderCatalog;
import org.kendar.llm.harness.llm.ProviderSettings;
import org.kendar.llm.harness.run.AgentRuns;
import org.kendar.llm.harness.run.RunRequest;
import org.kendar.llm.harness.settings.AgentSettings;
import org.kendar.llm.harness.settings.HarnessSettings;
import org.kendar.llm.harness.settings.HarnessSettingsLoader;
import org.kendar.llm.harness.settings.OAuthSettings;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.kendar.llm.harness.HarnessTestSupport.config;

/** The model clients authenticate the user of each call: per-user key, fallback, 401, fast provider, connect prompt. */
class ProviderClientAuthTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String OK = "{\"choices\":[{\"message\":{\"content\":\"hi\"},\"finish_reason\":\"stop\"}]}";

    @TempDir
    Path tmp;

    private HttpServer server;
    private final List<String> auths = Collections.synchronizedList(new ArrayList<>());
    private final List<String> authAndBody = Collections.synchronizedList(new ArrayList<>());
    private final AtomicInteger calls = new AtomicInteger();
    private volatile int[] statuses = {200};
    private TokenStore store;

    @BeforeEach
    void start() throws Exception {
        store = new FileTokenStore(tmp.resolve("tokens"));
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", ex -> {
            int n = calls.getAndIncrement();
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String auth = String.valueOf(ex.getRequestHeaders().getFirst("Authorization"));
            auths.add(auth);
            authAndBody.add(auth + "|" + body);
            int st = statuses[Math.min(n, statuses.length - 1)];
            byte[] out = (st == 200 ? OK : "{\"error\":\"no\"}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("content-type", "application/json");
            ex.sendResponseHeaders(st, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }

    private ProviderSettings provider(String name, String userAuth, String globalKey, Boolean fallback, Boolean fast) {
        return new ProviderSettings(name, "openai", url(), globalKey, "m", null, 0, 10, null, null, null, null, null, null,
                null, null, null, userAuth, null, fallback, null, fast, null, null, null, null, null);
    }

    private OAuthSources sources(ProviderSettings... providers) {
        return OAuthSources.from(List.of(), List.of(), List.of(providers), store,
                HttpClient.newHttpClient(), MAPPER, true);
    }

    private ProviderCatalog catalog(ProviderSettings... providers) {
        return new ProviderCatalog(List.of(providers), MAPPER, 4096, sources(providers).resolver());
    }

    private static HarnessPrincipal user(String id) {
        return HarnessPrincipal.of(id);
    }

    private static String as(String id, java.util.function.Supplier<String> call) {
        return CallerScope.call(id == null ? null : user(id), call);
    }

    private void key(String user, String provider, String key) {
        store.put(user, "provider:" + provider, ProviderTokenLogin.token(key));
    }

    @Test
    void aUserKeyOverridesTheGlobalKeyAndTwoUsersGetTheirOwn() {
        ModelClient c = catalog(provider("p", "token", "global", null, null)).client("p");
        key("alice", "p", "key-alice");
        key("bob", "p", "key-bob");
        assertEquals("hi", as("alice", () -> c.simpleComplete(null, "s", "u", 16)));
        as("bob", () -> c.simpleComplete(null, "s", "u", 16));
        assertEquals(List.of("Bearer key-alice", "Bearer key-bob"), auths);
    }

    @Test
    void twoUsersCallingAtTheSameTimeOnOneSharedClientNeverSeeEachOthersKey() throws Exception {
        ModelClient c = catalog(provider("p", "token", "global", null, null)).client("p");
        key("alice", "p", "key-alice");
        key("bob", "p", "key-bob");
        int rounds = 40;
        var start = new java.util.concurrent.CountDownLatch(1);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var futures = new ArrayList<java.util.concurrent.Future<?>>();
            for (String who : List.of("alice", "bob")) {
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < rounds; i++) as(who, () -> c.simpleComplete(null, "s", "from-" + who, 16));
                    return null;
                }));
            }
            start.countDown();
            for (var f : futures) f.get(60, java.util.concurrent.TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertEquals(2 * rounds, authAndBody.size());
        for (String call : authAndBody) {
            String who = call.contains("from-alice") ? "alice" : "bob";
            assertTrue(call.startsWith("Bearer key-" + who + "|"), call.substring(0, Math.min(40, call.length())));
        }
    }

    @Test
    void aCallWithNoScopeUsesTheGlobalKeyOnly() {
        ModelClient c = catalog(provider("p", "token", "global", null, null)).client("p");
        key("alice", "p", "key-alice");
        as(null, () -> c.simpleComplete(null, "s", "u", 16));
        assertEquals(List.of("Bearer global"), auths, "never another user's credential");
    }

    @Test
    void aUserWithoutACredentialNeedsToConnectUnlessTheFallbackIsOn() {
        ModelClient strict = catalog(provider("p", "token", "global", null, null)).client("p");
        LoginRequiredException e = assertThrows(LoginRequiredException.class,
                () -> as("carol", () -> strict.simpleComplete(null, "s", "u", 16)));
        assertEquals("provider:p", e.source());
        assertEquals(0, calls.get(), "nothing was sent");

        ModelClient lenient = catalog(provider("p", "token", "global", true, null)).client("p");
        as("carol", () -> lenient.simpleComplete(null, "s", "u", 16));
        assertEquals(List.of("Bearer global"), auths);
    }

    @Test
    void aProviderWithoutUserAuthIsUnchanged() {
        ModelClient c = catalog(provider("p", null, "global", null, null)).client("p");
        key("alice", "p", "key-alice");
        as("alice", () -> c.simpleComplete(null, "s", "u", 16));
        assertEquals(List.of("Bearer global"), auths);
    }

    @Test
    void a401RefreshesOnceAndNeverFallsBackToTheGlobalKey() {
        statuses = new int[]{401};
        ModelClient c = catalog(provider("p", "token", "global", true, null)).client("p");
        key("alice", "p", "key-alice");
        ModelException e = assertThrows(ModelException.class, () -> as("alice", () -> c.simpleComplete(null, "s", "u", 16)));
        assertTrue(e.getMessage().contains("401"), e.getMessage());
        assertEquals(List.of("Bearer key-alice", "Bearer key-alice"), auths);
        assertFalse(auths.contains("Bearer global"));
    }

    @Test
    void anOAuthTokenIsRefreshedForTheCall() throws Exception {
        try (FakeOAuthServer srv = new FakeOAuthServer()) {
            OAuthSettings oauth = new OAuthSettings("device_code", srv.base(), null, null, srv.base() + "/device",
                    "cid", null, null, null, null, null, null, null);
            ProviderSettings p = new ProviderSettings("work", "openai", url(), null, "m", null, 0, 10, null, null, null,
                    null, null, null, null, null, null, "oauth", oauth, null, null, null, null, null, null, null, null);
            OAuthSources s = sources(p);
            OAuthToken t = s.logins().get("provider:work").login(new UserInteraction() {
                @Override
                public void show(String message) {
                }

                @Override
                public String ask(String prompt) {
                    return null;
                }

                @Override
                public void openUrl(String url) {
                }
            });
            store.put("alice", "provider:work", new OAuthToken(t.access(), t.refresh(), 1, t.extra())); // expired
            ModelClient c = new ProviderCatalog(List.of(p), MAPPER, 4096, s.resolver()).client("work");
            as("alice", () -> c.simpleComplete(null, "s", "u", 16));
            assertEquals(List.of("Bearer access-2"), auths);
        }
    }

    @Test
    void theCallerIsCapturedOnceForACallWithRetries() {
        statuses = new int[]{500, 200};
        List<String> bound = new ArrayList<>();
        AuthSource source = caller -> {
            bound.add(caller == null ? "none" : caller.id());
            return () -> Map.of("Authorization", "Bearer for-" + (caller == null ? "none" : caller.id()));
        };
        OpenAiCompatModelClient c = new OpenAiCompatModelClient(new LlmSettings("openai", url(), "", "m", 100, 2, 10, 300,
                false, false, false, 0, false), MAPPER, 1).authSource(source);
        as("alice", () -> c.simpleComplete(null, "s", "u", 16));
        assertEquals(List.of("alice"), bound, "one bind for the call, the retry included");
        assertEquals(List.of("Bearer for-alice", "Bearer for-alice"), auths);
    }

    @Test
    void theFallbackChainSkipsAProviderTheUserCannotAuthenticate() {
        ProviderSettings first = new ProviderSettings("first", "openai", url(), "g1", "m", null, 0, 10, null, null, null,
                null, null, null, 1, null, null, "token", null, null, null, null, null, null, null, null, null);
        ProviderSettings second = new ProviderSettings("second", "openai", url(), "g2", "m", null, 0, 10, null, null, null,
                null, null, null, 2, null, null, null, null, null, null, null, null, null, null, null, null);
        ModelClient c = catalog(first, second).client("first");
        assertInstanceOf(FallbackModelClient.class, c);
        as("dora", () -> c.simpleComplete(null, "s", "u", 16));
        assertEquals(List.of("Bearer g2"), auths, "the second provider answered for a user with no key for the first");
        auths.clear();
        key("erin", "first", "key-erin");
        as("erin", () -> c.simpleComplete(null, "s", "u", 16));
        assertEquals(List.of("Bearer key-erin"), auths);
    }

    @Test
    void whenNoProviderOfTheChainCanAuthenticateTheFirstPromptIsShown() {
        ProviderSettings first = new ProviderSettings("first", "openai", url(), null, "m", null, 0, 10, null, null, null,
                null, null, null, 1, null, null, "token", null, null, null, null, null, null, null, null, null);
        ProviderSettings second = new ProviderSettings("second", "openai", url(), null, "m", null, 0, 10, null, null, null,
                null, null, null, 2, null, null, "token", null, null, null, null, null, null, null, null, null);
        ModelClient c = catalog(first, second).client("first");
        LoginRequiredException e = assertThrows(LoginRequiredException.class,
                () -> as("dora", () -> c.simpleComplete(null, "s", "u", 16)));
        assertEquals("provider:first", e.source());
        assertEquals(0, calls.get());
    }

    @Test
    void twoProvidersMarkedFastFailAtStartup() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> catalog(provider("a", null, "k", null, true), provider("b", null, "k", null, true)));
        assertTrue(e.getMessage().contains("'a'") && e.getMessage().contains("'b'") && e.getMessage().contains("fast"),
                e.getMessage());
        assertEquals("a", catalog(provider("a", null, "k", null, true), provider("b", null, "k", null, null))
                .fastProvider().name());
    }

    @Test
    void anOldFastModelOrAgentModelKeyIsAStartupErrorNamingTheReplacement() throws Exception {
        Path f = tmp.resolve("old.json");
        Files.writeString(f, "{\"fastModel\": {\"name\": \"ollama\"}}");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> HarnessSettingsLoader.load(f));
        assertTrue(e.getMessage().contains("fastModel") && e.getMessage().contains("providers")
                && e.getMessage().contains("fast"), e.getMessage());
        Files.writeString(f, "{\"agents\": [{\"name\": \"scout\", \"model\": {\"name\": \"ollama\"}}]}");
        e = assertThrows(IllegalArgumentException.class, () -> HarnessSettingsLoader.load(f));
        assertTrue(e.getMessage().contains("scout") && e.getMessage().contains("provider"), e.getMessage());
        Files.writeString(f, "{\"providers\": [{\"name\": \"h\", \"type\": \"ollama\", \"fast\": true}]}");
        assertTrue(HarnessSettingsLoader.load(f).providers().get(0).isFast());
    }

    private static RunRequest plainRun(String agent, String user) {
        return new RunRequest(user, agent, "sys", "user", List.of(), null, null, null, null,
                java.time.Duration.ofSeconds(30), null);
    }

    private AgentHarness harness(HarnessSettings settings, String active) {
        return new AgentHarnessBuilder().settings(settings).activeProvider(active).config(config(tmp))
                .withoutStandardTools().tokenStore(store).build();
    }

    @Test
    void aFastProviderWithUserAuthServesTheHelperCallsWithTheChatOwnersCredential() throws Exception {
        ProviderSettings main = provider("main", null, "global", null, null);
        ProviderSettings helper = provider("helper", "token", null, null, true);
        AgentHarness h = harness(HarnessSettings.builder().providers(List.of(main, helper)).build(), "main");
        key("alice", "helper", "key-alice");
        key("bob", "helper", "key-bob");
        AgentRuns os = h.services().lookup(AgentRuns.class).orElseThrow();
        os.classify("alice", "s", "u");
        os.classify("bob", "s", "u");
        assertEquals(List.of("Bearer key-alice", "Bearer key-bob"), auths);
        // no credential for the fast provider and no fallback: the connect message, never swallowed
        assertEquals("provider:helper", assertThrows(LoginRequiredException.class,
                () -> os.classify("carol", "s", "u")).source());
    }

    @Test
    void anAgentWithAProviderResolvesCredentialsThroughTheCatalogLikeTheMainModel() throws Exception {
        ProviderSettings main = provider("main", null, "global", null, null);
        ProviderSettings other = provider("other", "token", null, null, null);
        AgentSettings agent = new AgentSettings("scout", null, List.of(), "p", null, null, null, "other", null, null);
        AgentHarness h = harness(HarnessSettings.builder().providers(List.of(main, other)).agents(List.of(agent))
                .build(), "main");
        key("alice", "other", "key-alice");
        AgentRuns os = h.services().lookup(AgentRuns.class).orElseThrow();
        os.execute(plainRun("scout", "alice"));
        assertEquals(List.of("Bearer key-alice"), auths);
        assertThrows(LoginRequiredException.class, () -> os.execute(plainRun("scout", "bob")));
    }

    @Test
    void aTurnWithoutTheLoginEndsWithTheConnectMessageAndALoginRequiredEvent() throws Exception {
        ProviderSettings main = provider("main", "token", null, null, null);
        AgentHarness h = harness(HarnessSettings.builder().providers(List.of(main)).build(), "main");
        String chat = h.sessions().create("t", "alice").chatId();
        List<AgentEvent> events = Collections.synchronizedList(new ArrayList<>());
        Semaphore finished = new Semaphore(0);
        h.subscribe(chat, 0, ev -> {
            events.add(ev);
            if (ev.type().equals("run_finished")) finished.release();
        });
        h.start(chat, "hello");
        assertTrue(finished.tryAcquire(20, TimeUnit.SECONDS));
        AgentEvent login = events.stream().filter(e -> e.type().equals("login_required")).findFirst().orElseThrow();
        assertEquals("provider:main", login.data().path("source").asText());
        AgentEvent error = events.stream().filter(e -> e.type().equals("error")).findFirst().orElseThrow();
        assertTrue(error.data().path("message").asText().contains("/login provider:main"), error.toString());
        assertEquals(0, calls.get());
        key("alice", "main", "key-alice");
        events.clear();
        h.start(chat, "again");
        assertTrue(finished.tryAcquire(20, TimeUnit.SECONDS));
        assertEquals(List.of("Bearer key-alice"), auths, "once connected the same chat reaches the model");
    }

    @Test
    void theHarnessBuildsTheSessionProviderInItsCatalogWithoutTheUsersLogin() throws Exception {
        ProviderSettings main = provider("main", "token", "global", true, null);
        ProviderSettings session = main.overridden(null, url(), "other-model", 4096);
        assertNull(session.userAuth());
        assertNull(session.allowGlobalFallback());
        AgentHarness h = new AgentHarnessBuilder().settings(HarnessSettings.builder().providers(List.of(main)).build())
                .activeProvider(ProviderCatalog.CUSTOM).sessionProvider(session).config(config(tmp))
                .withoutStandardTools().tokenStore(store).build();
        assertEquals(ProviderCatalog.CUSTOM, h.currentProvider());
        key("alice", "main", "key-alice");
        ModelClient c = h.providers().client(ProviderCatalog.CUSTOM);
        as("alice", () -> c.simpleComplete(null, "s", "u", 16));
        assertEquals(List.of("Bearer global"), auths, "an overridden URL never gets a user's key");
    }

    @Test
    void switchingToAProviderTheUserHasNoCredentialForWarnsAtSwitchTime() throws Exception {
        ProviderSettings main = provider("main", null, "global", null, null);
        ProviderSettings work = provider("work", "token", null, null, null);
        ProviderSettings shared = provider("shared", "token", "global", true, null);
        AgentHarness h = harness(HarnessSettings.builder().providers(List.of(main, work, shared)).build(), "main");
        String chat = h.sessions().create("t", "alice").chatId();

        AgentHarness.SwitchResult r = h.switchModel(chat, "work", false);
        assertEquals(AgentHarness.SwitchStatus.SWITCHED, r.status(), "the switch itself still happens");
        assertTrue(r.message().contains("Warning") && r.message().contains("/login provider:work"), r.message());
        assertEquals("not connected", h.providerState(chat, "work"));
        assertEquals("shared key", h.providerState(chat, "shared"));
        assertEquals("", h.providerState(chat, "main"));

        key("alice", "work", "key-alice");
        assertEquals("connected", h.providerState(chat, "work"));
        assertFalse(h.switchModel(chat, "work", false).message().contains("Warning"));
        assertFalse(h.switchModel(chat, "shared", false).message().contains("Warning"));
    }

    @Test
    void aProviderCallReportsWhichKindOfCredentialItCarriedNeverTheCredential() {
        ProviderSettings p = provider("p", "token", "global", true, null);
        ProviderCatalog c = catalog(p);
        List<String> seen = Collections.synchronizedList(new ArrayList<>());
        c.onCredentialUse((user, provider, kind) -> seen.add(provider + ":" + kind));
        ModelClient client = c.client("p");
        key("alice", "p", "key-alice");
        as("alice", () -> client.simpleComplete(null, "s", "u", 16));
        as("bob", () -> client.simpleComplete(null, "s", "u", 16));
        as(null, () -> client.simpleComplete(null, "s", "u", 16));
        assertEquals(List.of("p:user", "p:shared", "p:shared"), seen);
    }

    @Test
    void loginOfAProviderKeyAsksThroughTheSecretInputAndStoresIt() {
        ProviderSettings p = provider("p", "token", null, null, null);
        AgentHarness h = harness(HarnessSettings.builder().providers(List.of(p)).build(), "p");
        List<String> prompts = new ArrayList<>();
        assertTrue(h.commands().execute("c", "/login provider:p").output().contains("cannot ask"),
                "no secret input: the login says so");
        h.commands().secretInput(prompt -> {
            prompts.add(prompt);
            return "  typed-key ";
        });
        String out = h.commands().execute("c", "/login provider:p").output();
        assertTrue(out.contains("Logged in to provider:p"), out);
        assertFalse(out.contains("typed-key"), "the key is never echoed back");
        assertEquals(List.of("API key for p: "), prompts);
        assertEquals("typed-key", store.get(null, "provider:p").orElseThrow().access());
    }

    @Test
    void reloadingTheProvidersChangesTheModeOfARunningHarnessWithoutARestart() throws Exception {
        ProviderSettings global = provider("p", null, "global", null, null);
        AgentHarness h = harness(HarnessSettings.builder().providers(List.of(global)).build(), "p");
        ModelClient active = h.providers().client("p");
        key("alice", "p", "key-alice");
        AgentRuns os = h.services().lookup(AgentRuns.class).orElseThrow();
        assertEquals("hi", as("alice", () -> active.simpleComplete(null, "s", "u", 16)));
        assertEquals(List.of("Bearer global"), auths, "before: the global key");

        h.reloadProviders(List.of(provider("p", "token", "global", null, null)), null);
        as("alice", () -> h.providers().client("p").simpleComplete(null, "s", "u", 16));
        assertEquals("Bearer key-alice", auths.get(1), "after: the user's own key");
        assertThrows(LoginRequiredException.class,
                () -> as("carol", () -> h.providers().client("p").simpleComplete(null, "s", "u", 16)));
        assertEquals("connected", h.providerState(h.sessions().create("t", "alice").chatId(), "p"));
        assertTrue(h.auth().logins().containsKey("provider:p"));

        h.reloadProviders(List.of(provider("p", null, "global", null, null)), null);
        assertFalse(h.auth().logins().containsKey("provider:p"), "the login of a provider without userAuth is gone");
    }

    @Test
    void reloadingTheProvidersSwitchesTheActiveModelAndTheFastModelAndKeepsRunningOnesSafe() throws Exception {
        ProviderSettings main = provider("main", null, "global", null, null);
        ProviderSettings helper = provider("helper", null, "global", null, true);
        AgentHarness h = harness(HarnessSettings.builder().providers(List.of(main, helper)).build(), "main");
        AgentRuns os = h.services().lookup(AgentRuns.class).orElseThrow();
        os.classify("alice", "s", "u");
        assertEquals(List.of("Bearer global"), auths);

        // the helper now needs each user's own key
        h.reloadProviders(List.of(main, provider("helper", "token", null, null, true)), null);
        assertThrows(LoginRequiredException.class, () -> os.classify("alice", "s", "u"));
        key("alice", "helper", "key-alice");
        os.classify("alice", "s", "u");
        assertEquals("Bearer key-alice", auths.get(auths.size() - 1));

        // an invalid list changes nothing
        assertThrows(IllegalArgumentException.class, () -> h.reloadProviders(List.of(
                provider("a", null, "g", null, true), provider("b", null, "g", null, true)), null));
        os.classify("alice", "s", "u");

        // a helper model that appears needs a restart, and says so
        AgentHarness plain = harness(HarnessSettings.builder().providers(List.of(main)).build(), "main");
        var r = plain.reloadProviders(List.of(main, helper), null);
        assertTrue(r.notices().stream().anyMatch(n -> n.contains("helper model") && n.contains("restart")),
                r.notices().toString());

        // the active provider removed: it keeps running and says so
        var gone = h.reloadProviders(List.of(helper), null);
        assertTrue(gone.notices().stream().anyMatch(n -> n.contains("'main'")), gone.notices().toString());
    }

    @Test
    void theActiveModelFollowsAChangedDefaultProvider() throws Exception {
        ProviderSettings a = provider("a", null, "key-a", null, null);
        ProviderSettings b = provider("b", null, "key-b", null, null);
        AgentHarness h = harness(HarnessSettings.builder().providers(List.of(a, b)).defaultProvider("a").build(), null);
        AgentRuns os = h.services().lookup(AgentRuns.class).orElseThrow();
        assertEquals("a", h.currentProvider());
        os.classify("alice", "s", "u");

        var r = h.reloadProviders(List.of(a, b), "b");
        assertTrue(r.notices().isEmpty(), r.notices().toString());
        assertEquals("b", h.currentProvider());
        os.classify("alice", "s", "u");
        assertEquals(List.of("Bearer key-a", "Bearer key-b"), auths);

        // still the default: it keeps following
        h.reloadProviders(List.of(a, b), "a");
        assertEquals("a", h.currentProvider());
    }

    @Test
    void aModelChosenApartFromTheDefaultStays() throws Exception {
        ProviderSettings a = provider("a", null, "key-a", null, null);
        ProviderSettings b = provider("b", null, "key-b", null, null);
        ProviderSettings c = provider("c", null, "key-c", null, null);
        AgentHarness h = harness(HarnessSettings.builder().providers(List.of(a, b, c)).defaultProvider("a").build(), "c");
        assertEquals("c", h.currentProvider());
        h.reloadProviders(List.of(a, b, c), "b");
        assertEquals("c", h.currentProvider());
        h.services().lookup(AgentRuns.class).orElseThrow().classify("alice", "s", "u");
        assertEquals(List.of("Bearer key-c"), auths);
    }

    @Test
    void anUnknownDefaultProviderIsRefusedAndChangesNothing() {
        ProviderSettings a = provider("a", null, "key-a", null, null);
        ProviderSettings b = provider("b", null, "key-b", null, null);
        AgentHarness h = harness(HarnessSettings.builder().providers(List.of(a)).defaultProvider("a").build(), null);
        assertThrows(IllegalArgumentException.class, () -> h.reloadProviders(List.of(a, b), "nope"));
        assertNull(h.providers().find("b"), "the providers are not replaced");
        assertEquals("a", h.currentProvider());
        // the default is still "a": the active model follows the next change
        h.reloadProviders(List.of(a, b), "b");
        assertEquals("b", h.currentProvider());
    }

    @Test
    void aHarnessStartedWithoutProvidersGetsAModelWhenADefaultIsSet() throws Exception {
        AgentHarness h = new AgentHarnessBuilder().settings(HarnessSettings.builder().build())
                .noProviderMessage("no provider yet").config(config(tmp))
                .withoutStandardTools().tokenStore(store).build();
        AgentRuns os = h.services().lookup(AgentRuns.class).orElseThrow();
        Exception before = assertThrows(Exception.class, () -> os.classify("alice", "s", "u"));
        assertTrue(String.valueOf(before.getMessage()).contains("no provider yet"), before.toString());

        ProviderSettings p = provider("p", null, "key-p", null, null);
        h.reloadProviders(List.of(p), null);
        assertThrows(Exception.class, () -> os.classify("alice", "s", "u"), "added but not the default: still none");

        var r = h.reloadProviders(List.of(p), "p");
        assertTrue(r.notices().isEmpty(), r.notices().toString());
        assertEquals("p", h.currentProvider());
        assertEquals("hi", os.classify("alice", "s", "u"));
        assertEquals(List.of("Bearer key-p"), auths);
    }
}
