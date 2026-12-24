package org.kendar.llm.web;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.llm.LiteLlmAdminClient;
import org.kendar.llm.harness.llm.LiteLlmKeyProvisioner;
import org.kendar.llm.harness.llm.LiteLlmLimits;
import org.kendar.llm.harness.llm.ProviderSettings;
import org.kendar.llm.web.commons.ApiException;
import org.kendar.llm.web.commons.JllmProperties;
import org.kendar.llm.web.commons.OAuthApi;
import org.kendar.llm.web.commons.admin.LiteLlmKeys;
import org.kendar.llm.web.spring.LiteLlmAdminController;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The LiteLLM key triggers of the web layer, over a fake provisioner (no proxy). */
class LiteLlmWebTest {

    @TempDir
    Path root;

    private WebauthFixture f;
    private FakeProvisioner prov;
    private LiteLlmKeys keys;
    private ListAppender<ILoggingEvent> logs;
    private Logger audit;

    /** In-memory stand-in of the proxy. */
    static final class FakeProvisioner implements LiteLlmKeyProvisioner {
        final Map<String, String> keyByUser = new ConcurrentHashMap<>();
        final List<String> calls = new java.util.concurrent.CopyOnWriteArrayList<>();
        final List<LiteLlmLimits> limitsSeen = new java.util.concurrent.CopyOnWriteArrayList<>();
        volatile boolean failCreate;
        volatile boolean failDelete;
        private int n;

        @Override
        public synchronized Provisioned create(String userId, String role, LiteLlmLimits limits) {
            calls.add("create " + userId + " " + role);
            if (failCreate) throw new IllegalStateException("proxy down");
            limitsSeen.add(limits);
            String key = "sk-fake-" + userId + "-" + (++n);
            keyByUser.put(userId, key);
            return new Provisioned(key, true);
        }

        @Override
        public void update(String userId, String key, LiteLlmLimits limits) {
            calls.add("update " + userId);
            limitsSeen.add(limits);
        }

        @Override
        public void delete(String userId) {
            calls.add("delete " + userId);
            if (failDelete) throw new IllegalStateException("proxy down");
            keyByUser.remove(userId);
        }

        @Override
        public synchronized Provisioned sync(String userId, String role, String existingKey, LiteLlmLimits limits) {
            if (existingKey == null || !existingKey.equals(keyByUser.get(userId))) return create(userId, role, limits);
            update(userId, existingKey, limits);
            return new Provisioned(existingKey, false);
        }
    }

    private record Rita() implements org.kendar.llm.harness.identity.Principal {
        @Override public String id() { return "rita"; }
        @Override public boolean admin() { return false; }
    }

    private static ProviderSettings litellm(boolean provisioned) {
        return new ProviderSettings("litellm", "litellm", "http://127.0.0.1:9/v1", null, "m", null, 0, 1, null, null, null,
                null, null, null, null, null, null, "token", null, null, null, null, null, null, null, provisioned ? true : null, null);
    }

    @BeforeEach
    void setUp() throws Exception {
        f = new WebauthFixture(root);
        f.harness.reloadProviders(List.of(litellm(true)), null);
        forgetKeys(); // the token store of the harness may outlive the test
        prov = new FakeProvisioner();
        keys = new LiteLlmKeys(f.harness, f.users, f.permissions, prov,
                u -> Optional.of(new LiteLlmAdminClient.SpendInfo(2.5, 10.0, null)),
                new LiteLlmLimits(5.0, "30d", null, null, null, null), Clock.systemUTC(), Runnable::run, org.kendar.llm.cluster.Cluster.memory());
        f.useLiteLlm(keys);
        audit = (Logger) LoggerFactory.getLogger("jllm.audit");
        logs = new ListAppender<>();
        logs.start();
        audit.addAppender(logs);
        ((Logger) LoggerFactory.getLogger(LiteLlmKeys.class)).addAppender(logs);
    }

    private void forgetKeys() {
        for (String u : List.of("admin", "rita", "gus", "newbie")) {
            f.harness.auth().tokenStore().remove(u, "provider:litellm");
        }
    }

    @AfterEach
    void tearDown() {
        forgetKeys();
        audit.detachAppender(logs);
        ((Logger) LoggerFactory.getLogger(LiteLlmKeys.class)).detachAppender(logs);
    }

    private String tokenOf(String user) {
        return f.harness.auth().tokenStore().get(user, "provider:litellm").map(t -> t.access()).orElse(null);
    }

    @Test
    void firstPasswordSignInMakesTheKeyOnceAndStoresItAsTheProviderCredential() throws Exception {
        f.signIn("rita");
        assertEquals(List.of("create rita reader"), prov.calls);
        assertEquals(prov.keyByUser.get("rita"), tokenOf("rita"));
        assertEquals(5.0, prov.limitsSeen.get(0).maxBudget(), "a role without limits gets the defaults");
        f.signIn("rita");
        assertEquals(1, prov.calls.size(), "a user who has a key is not provisioned again");
        assertTrue(f.audit.contains("litellm.key.create system rita"), f.audit.toString());
    }

    @Test
    void theKeyIsMadeInTheBackgroundAfterTheSignInReturns() throws Exception {
        var gate = new java.util.concurrent.CountDownLatch(1);
        var gated = new LiteLlmKeyProvisioner() {
            @Override public Provisioned create(String u, String r, LiteLlmLimits l) { return prov.create(u, r, l); }
            @Override public void update(String u, String k, LiteLlmLimits l) { prov.update(u, k, l); }
            @Override public void delete(String u) { prov.delete(u); }
            @Override public Provisioned sync(String u, String r, String k, LiteLlmLimits l) {
                try {
                    gate.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
                return prov.sync(u, r, k, l);
            }
        };
        var pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var async = new LiteLlmKeys(f.harness, f.users, f.permissions, gated, u -> Optional.empty(),
                    new LiteLlmLimits(5.0, "30d", null, null, null, null), Clock.systemUTC(), pool, org.kendar.llm.cluster.Cluster.memory());
            f.useLiteLlm(async);
            f.signIn("rita"); // returns while the proxy call is still blocked
            assertNull(tokenOf("rita"), "the user has no key until the background call lands");
            assertFalse(async.awaitIdle(java.time.Duration.ofMillis(50)), "the task is still pending");
            gate.countDown();
            assertTrue(async.awaitIdle(java.time.Duration.ofSeconds(10)));
            assertEquals(prov.keyByUser.get("rita"), tokenOf("rita"));
        } finally {
            gate.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void aFullQueueIsAuditedAndNeverBreaksTheSignIn() throws Exception {
        Executor refusing = r -> {
            throw new java.util.concurrent.RejectedExecutionException("full");
        };
        var full = new LiteLlmKeys(f.harness, f.users, f.permissions, prov, u -> Optional.empty(), LiteLlmLimits.NONE,
                Clock.systemUTC(), refusing, org.kendar.llm.cluster.Cluster.memory());
        f.useLiteLlm(full);
        f.signIn("rita");
        assertNull(tokenOf("rita"));
        assertTrue(full.awaitIdle(java.time.Duration.ofSeconds(1)));
        assertTrue(f.audit.contains("litellm.sync.failed system rita"), f.audit.toString());
    }

    @Test
    void aFailedCreateNeverBreaksTheSignInAndIsAudited() throws Exception {
        prov.failCreate = true;
        f.signIn("rita"); // throws when the sign-in fails
        assertNull(tokenOf("rita"));
        assertTrue(f.audit.contains("litellm.sync.failed system rita"), f.audit.toString());
        prov.failCreate = false;
        f.signIn("rita");
        assertNotNull(tokenOf("rita"), "the next sign-in makes it");
    }

    @Test
    void anAdminCreatedUserGetsAKeyAndTheKeyNeverReachesFilesLogsOrAudit() throws Exception {
        Cookie admin = f.signIn("admin");
        f.send(admin, "POST", "/api/admin/users", Map.of("id", "newbie", "role", "reader", "password", "Str0ng-pass-word!"))
                .andExpect(status().isCreated());
        String key = prov.keyByUser.get("newbie");
        assertNotNull(key);
        assertEquals(key, tokenOf("newbie"));
        assertFalse(f.audit.stream().anyMatch(a -> a.contains(key)));
        for (ILoggingEvent e : logs.list) assertFalse(e.getFormattedMessage().contains(key), e.getFormattedMessage());
        try (Stream<Path> files = Files.walk(root)) {
            for (Path p : files.filter(Files::isRegularFile).filter(x -> !x.toString().contains("tokens")).toList()) {
                assertFalse(Files.readString(p).contains(key), p.toString());
            }
        }
    }

    @Test
    void aRoleChangeAndARoleSaveBringTheKeyToTheNewLimits() throws Exception {
        Cookie admin = f.signIn("admin");
        f.signIn("rita");
        prov.calls.clear();
        prov.limitsSeen.clear();
        f.send(admin, "PUT", "/api/admin/roles/guest", Map.of("tools", List.of("web_fetch"),
                "settings", Map.of("litellm", Map.of("max_budget", 1.5, "rpm_limit", 10)))).andExpect(status().isOk());
        assertEquals(List.of("create gus guest"), prov.calls, "the member of the role who has no key gets one");
        prov.calls.clear();
        prov.limitsSeen.clear();
        f.send(admin, "PUT", "/api/admin/users/rita", Map.of("role", "guest")).andExpect(status().isOk());
        assertEquals(List.of("update rita"), prov.calls);
        assertEquals(1.5, prov.limitsSeen.get(0).maxBudget());
        assertEquals(10, prov.limitsSeen.get(0).rpmLimit());
        f.send(admin, "PUT", "/api/admin/roles/guest", Map.of("tools", List.of("web_fetch"),
                "settings", Map.of("litellm", Map.of("max_budget", 3)))).andExpect(status().isOk());
        assertEquals(List.of("update rita", "update gus", "update rita"), prov.calls, "a role save updates its members");
        assertEquals(3.0, prov.limitsSeen.get(1).maxBudget());
        assertTrue(f.audit.stream().anyMatch(a -> a.startsWith("litellm.key.update")), f.audit.toString());
    }

    @Test
    void invalidLimitsAreRefusedAndValidOnesRoundTrip() throws Exception {
        Cookie admin = f.signIn("admin");
        for (Object bad : List.of(Map.of("max_budget", -1), Map.of("rpm_limit", 0), Map.of("budget_duration", "soon"),
                Map.of("max_budget", 1, "budget_duration", "5y"), Map.of("bogus", 1), Map.of("models", "gpt"),
                Map.of("budget_duration", "30d"))) {
            f.send(admin, "PUT", "/api/admin/roles/guest", Map.of("tools", List.of("web_fetch"),
                    "settings", Map.of("litellm", bad))).andExpect(status().isBadRequest());
        }
        Map<String, Object> good = Map.of("max_budget", 12.5, "budget_duration", "30d", "rpm_limit", 60, "tpm_limit", 100000,
                "models", List.of("gpt-4.1"), "team_id", "t1");
        f.send(admin, "PUT", "/api/admin/roles/guest", Map.of("tools", List.of("web_fetch"),
                "settings", Map.of("litellm", good))).andExpect(status().isOk());
        f.get(admin, "/api/admin/roles/guest/settings").andExpect(status().isOk())
                .andExpect(jsonPath("$.litellm.max_budget").value(12.5))
                .andExpect(jsonPath("$.litellm.budget_duration").value("30d"))
                .andExpect(jsonPath("$.litellm.models[0]").value("gpt-4.1"));
        f.send(admin, "PUT", "/api/admin/roles/guest/settings/litellm", Map.of("max_budget", -2))
                .andExpect(status().isBadRequest());
    }

    @Test
    void theKeyStepBlocksTheUserDeleteUntilTheProxyAnswers() throws Exception {
        f.lifecycle.register("litellm-key", keys::delete);
        Cookie admin = f.signIn("admin");
        f.signIn("gus");
        prov.failDelete = true;
        f.send(admin, "DELETE", "/api/admin/users/gus", null).andExpect(status().isInternalServerError());
        assertTrue(f.users.exists("gus"), "kept for a retry");
        prov.failDelete = false;
        f.send(admin, "DELETE", "/api/admin/users/gus", null).andExpect(status().isNoContent());
        assertFalse(f.users.exists("gus"));
        assertNull(prov.keyByUser.get("gus"));
        assertTrue(f.audit.contains("litellm.key.delete admin gus"), f.audit.toString());
    }

    @Test
    void syncAndStatusAreAdminOnlyAndReportFailuresWithoutKeys() throws Exception {
        var mvc = f.mvcWith(List.of(new LiteLlmAdminController(keys)));
        Cookie admin = f.signIn("admin");
        Cookie rita = f.signIn("rita");
        prov.keyByUser.clear();
        f.users.all().forEach(u -> f.harness.auth().tokenStore().remove(u.id(), "provider:litellm"));
        mvc.perform(post("/api/admin/litellm/sync").cookie(rita)).andExpect(status().isForbidden());
        mvc.perform(get("/api/admin/litellm/status").cookie(rita)).andExpect(status().isForbidden());
        mvc.perform(get("/api/admin/litellm/status").cookie(admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$.configured").value(true)).andExpect(jsonPath("$.usersWithKey").value(0));
        mvc.perform(post("/api/admin/litellm/sync").param("user", "nobody").cookie(admin)).andExpect(status().isNotFound());
        mvc.perform(post("/api/admin/litellm/sync").param("user", "rita").cookie(admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$.created").value(1));
        assertNotNull(tokenOf("rita"));
        prov.failCreate = true;
        mvc.perform(post("/api/admin/litellm/sync").cookie(admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$.failed[0].error").exists());
        assertTrue(f.audit.stream().anyMatch(a -> a.startsWith("litellm.sync ")), f.audit.toString());
        assertTrue(f.audit.stream().anyMatch(a -> a.startsWith("litellm.sync.failed ")), f.audit.toString());
    }

    @Test
    void aProvisionedProviderRejectsAUserEnteredKeyAndHidesTheField() {
        var api = new OAuthApi(f.harness, new JllmProperties(null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null), id -> true, keys, org.kendar.llm.cluster.Cluster.memory());
        var user = new Rita();
        ApiException e = assertThrows(ApiException.class, () -> api.setToken("provider:litellm", "sk-mine", null, user));
        assertEquals(403, e.status());
        assertNull(tokenOf("rita"));
        @SuppressWarnings("unchecked")
        var sources = (List<Map<String, Object>>) api.list(user).get("sources");
        Map<String, Object> row = sources.stream().filter(m -> "provider:litellm".equals(m.get("source"))).findFirst()
                .orElseThrow();
        assertEquals(false, row.get("canSetToken"));
        assertEquals(true, row.get("provisioned"));
        @SuppressWarnings("unchecked")
        var budget = (Map<String, Object>) row.get("budget");
        assertEquals(7.5, (double) budget.get("remaining"));
    }

    @Test
    void theProvisionedFlagIsOnlyForLiteLlmWithUserKeys() {
        assertThrows(IllegalArgumentException.class, () -> new ProviderSettings("p", "openai", null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, "token", null, null, null, null, null, null,
                null, true, null));
        assertThrows(IllegalArgumentException.class, () -> new ProviderSettings("p", "litellm", null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, true, null));
        assertTrue(litellm(true).isProvisioned());
    }

    @Test
    void notConfiguredDoesNothing() throws Exception {
        f.useLiteLlm(LiteLlmKeys.disabled());
        f.signIn("rita");
        assertEquals(List.of(), prov.calls);
        assertFalse(LiteLlmKeys.disabled().enabled());
        assertEquals(Map.of("configured", false), LiteLlmKeys.disabled().status());
        assertEquals(409, assertThrows(ApiException.class, () -> LiteLlmKeys.disabled().syncNow(null)).status());
        assertEquals(new ArrayList<String>(), LiteLlmKeys.disabled().sources());
    }
}
