package org.kendar.llm.web.commons;

import org.kendar.llm.harness.identity.Principal;

import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.auth.CallerScope;
import org.kendar.llm.harness.auth.HarnessPrincipal;
import org.kendar.llm.harness.auth.LoginRequiredException;
import org.kendar.llm.harness.auth.ProviderTokenLogin;
import org.kendar.llm.harness.auth.SharedCredentialUnavailableException;
import org.kendar.llm.harness.auth.OAuthException;
import org.kendar.llm.harness.auth.OAuthLogin;
import org.kendar.llm.harness.auth.OAuthToken;
import org.kendar.llm.harness.auth.RedirectTarget;
import org.kendar.llm.harness.auth.UserInteraction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;

/**
 * OAuth logins of REST APIs, MCP servers and plugin connections through the browser, with the redirect sent to this server:
 * <ul>
 *   <li>{@code POST /api/oauth/{source}/start}: starts the login of the signed-in user, returns the URL to open;</li>
 *   <li>{@code GET /oauth/callback}: where the authorization server sends the browser back; the {@code state} is
 *       single-use, expires with the login (10 minutes) and must come from the user who started it;</li>
 *   <li>{@code GET /api/oauth}: the user's sources and whether they are connected (never a token);</li>
 *   <li>{@code DELETE /api/oauth/{source}}: logout.</li>
 * </ul>
 * {@code /login api:<x>} typed in a chat goes through the same start. The redirect URI is
 * {@code <jllm.web.public-url>/oauth/callback}, exact, so the public URL must be set when a per-user source uses the
 * authorization code flow.
 */
public class OAuthApi {

    private static final Logger log = LoggerFactory.getLogger(OAuthApi.class);
    public static final String CALLBACK = "/oauth/callback";

    /** One login of this node waiting for its redirect. */
    private record Pending(String userId, String source, Instant expires, CompletableFuture<String> code,
                           CompletableFuture<Boolean> outcome) {
    }

    /** Cluster keys: the pending login ({@code {userId, source}}, read by the node the redirect reaches), its outcome, the running slot. */
    static final String PENDING = "oauth:pending:";
    static final String OUTCOME = "oauth:outcome:";
    static final String RUNNING = "oauth:running:";
    static final String TESTS = "oauth:test:";
    /** The signal that hands a redirect to the node whose login waits for it: {@code {state, code, error}}. */
    static final String CALLBACK_SIGNAL = "oauth.callback";
    /** The signal that stops the logins of a removed user on every node: the payload is the user id. */
    static final String FORGET_SIGNAL = "oauth.forget";

    /** A login running on this node: its store key (the user id, null for a shared login) and its thread. */
    private record Running(String key, Thread thread, java.util.concurrent.atomic.AtomicBoolean dropped) {
    }

    private final Map<String, Running> running = new ConcurrentHashMap<>();
    private static final Duration PENDING_TTL = Duration.ofMinutes(10);
    private static final Duration OUTCOME_WAIT = Duration.ofSeconds(30);
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    private final AgentHarness harness;
    private final String publicUrl;
    private final LoginRequirements requirements;
    private final org.kendar.llm.cluster.Cluster cluster;
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();

    private final Predicate<String> mayOwnProviderKey;
    private volatile java.util.function.Function<String, HarnessPrincipal> principals = HarnessPrincipal::of;

    /** How a user id becomes a principal with its roles (the shared-credential allow-list reads them). */
    public OAuthApi principals(java.util.function.Function<String, HarnessPrincipal> principals) {
        this.principals = principals;
        return this;
    }
    private final org.kendar.llm.web.commons.admin.LiteLlmKeys liteLlm;

    /**
     * @param mayOwnProviderKey whether the user (by id) may enter their own key for a provider; the administrator
     *                          always may. {@code id -> true} when the application has no roles
     * @param cluster           where logins wait for their redirect, which may reach any node
     */
    public OAuthApi(AgentHarness harness, JllmProperties props, Predicate<String> mayOwnProviderKey,
                    org.kendar.llm.web.commons.admin.LiteLlmKeys liteLlm, org.kendar.llm.cluster.Cluster cluster) {
        this.liteLlm = liteLlm;
        this.cluster = cluster;
        cluster.signals().subscribe(CALLBACK_SIGNAL, s -> {
            if (!cluster.nodeId().equals(s.origin())) redirected(s.payload());
        });
        cluster.signals().subscribe(FORGET_SIGNAL, s -> {
            if (!cluster.nodeId().equals(s.origin())) dropLocal(s.payload());
        });
        // a deleted or disabled user: their logins in progress stop, on every node, before their tokens go
        harness.services().lookup(org.kendar.llm.harness.identity.UserLifecycle.class).ifPresent(l -> l.register(
                "oauth-logins", org.kendar.llm.harness.identity.UserLifecycle.Phase.REVOKE, this::forgetUser));
        this.harness = harness;
        this.mayOwnProviderKey = mayOwnProviderKey;
        this.publicUrl = LoginRequirements.publicUrl(props);
        this.requirements = LoginRequirements.of(harness, props);
    }

    /**
     * Refuses to start, naming the source, when a per-user source cannot work: tokens of several users in an
     * unencrypted store, or an authorization code login without a public URL to redirect to. Runs once every plugin is
     * loaded: their connections are sources too.
     */
    public void check() {
        for (String source : harness.auth().oauth().names()) {
            if (!harness.auth().oauth().perUser(source)) continue;
            requirements.problem(source, true, harness.auth().oauth().needsRedirect(source)).ifPresent(why -> {
                throw new IllegalStateException(why);
            });
        }
        harness.commands().webLogin(this::startFromChat);
    }

    // ---- start

    /** The {@code /login <name>} of a web chat: same path as the button. */
    private String startFromChat(String chatId, String userId, String key, String name) {
        Started s = start(chatId, userId, key, name);
        return s.error != null ? s.error : s.url != null ? "Open this link to connect " + name + ": " + s.url
                : s.message;
    }

    private record Started(String url, String message, String error) {
    }

    /** Starts the login of {@code user}; the URL to open (or the message to show) as {@code authorizeUrl}/{@code message}. */
    public Map<String, Object> start(String source, String chatId, Boolean shared, Principal user) {
        if (user == null) throw new ApiException(401, "Sign in first");
        String key = keyFor(user, source, Boolean.TRUE.equals(shared));
        if (!harness.auth().logins().containsKey(source)) throw new ApiException(404, "Unknown login " + source);
        Started s = start(chatId, user.id(), key, source);
        if (s.error != null) throw new ApiException(409, s.error);
        Map<String, Object> out = new LinkedHashMap<>();
        if (s.url != null) out.put("authorizeUrl", s.url);
        if (s.message != null) out.put("message", s.message);
        return out;
    }

    /** The store key of the user's login: their id for a per-user source; the shared login only for the admin. */
    private String keyFor(Principal user, String source, boolean shared) {
        if (!shared && harness.auth().oauth().perUser(source)) return user.id();
        var plugin = harness.auth().oauth().plugin(source);
        if (shared && plugin != null && plugin.connection().perUser()) {
            throw new ApiException(400, source + " has no shared login: every user connects their own account");
        }
        if (!user.admin()) {
            throw new ApiException(403, source + " has one login shared by every user: only the "
                    + "administrator can change it");
        }
        return null;
    }

    /** Runs the login on a virtual thread; returns once it has a URL (or a device code) to show. */
    private Started start(String chatId, String userId, String key, String name) {
        OAuthLogin login = harness.auth().logins().get(name);
        if (login == null) return new Started(null, null, "Unknown login " + name);
        purge();
        String slot = RUNNING + (key == null ? "-" : key) + "/" + name;
        CompletableFuture<Started> first = new CompletableFuture<>();
        CompletableFuture<Boolean> done = new CompletableFuture<>();
        var dropped = new java.util.concurrent.atomic.AtomicBoolean();
        Thread t = Thread.ofPlatform().daemon().name("oauth-" + name).unstarted(() -> {
            String outcome;
            boolean ok = false;
            try {
                OAuthToken token = login.login(new UserInteraction() {
                    @Override
                    public void show(String message) {
                        first.complete(new Started(null, message, null));
                    }

                    @Override
                    public String ask(String prompt) {
                        return null;
                    }

                    @Override
                    public void openUrl(String url) {
                        first.complete(new Started(url, null, null));
                    }
                }, new WebTarget(userId, name, done, dropped));
                synchronized (dropped) { // a removed user gets no token, even one that arrived meanwhile
                    if (dropped.get()) throw new OAuthException("access_denied", "the user was removed");
                    harness.auth().saveLogin(key, name, token);
                }
                outcome = "Connected to " + name;
                ok = true;
            } catch (OAuthException e) {
                outcome = "Login to " + name + " failed (" + e.code() + ")";
            } catch (RuntimeException e) { // boundary: login thread top level: the outcome is reported to the user
                log.warn("Login to {} failed", name, e);
                outcome = "Login to " + name + " failed";
            } finally {
                running.remove(slot);
                try {
                    cluster.expiring().remove(slot);
                } catch (org.kendar.llm.cluster.ClusterUnavailableException e) {
                    log.warn("Login slot {} not freed (it expires by itself): {}", name, e.getMessage());
                }
            }
            done.complete(ok);
            first.complete(new Started(null, null, outcome));
            harness.auth().loginFinished(chatId, name, ok, outcome);
        });
        try {
            if (!cluster.expiring().putIfAbsent(slot, cluster.nodeId(), PENDING_TTL)) {
                return new Started(null, null, "A login to " + name + " is already in progress");
            }
        } catch (org.kendar.llm.cluster.ClusterUnavailableException e) {
            log.warn("Login to {} not started: {}", name, e.getMessage());
            return new Started(null, null, "Login to " + name + " is unavailable now; try again later");
        }
        running.put(slot, new Running(key, t, dropped));
        t.start();
        try {
            return first.get(20, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            return new Started(null, "Login to " + name + " started", null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Started(null, null, "interrupted");
        } catch (ExecutionException e) {
            return new Started(null, null, "Login to " + name + " failed");
        }
    }

    /** The redirect of a web login: registered under its state until the callback, or the login's timeout. */
    private final class WebTarget implements RedirectTarget {
        private final String userId;
        private final String source;
        private final CompletableFuture<Boolean> done;
        private final java.util.concurrent.atomic.AtomicBoolean dropped;

        WebTarget(String userId, String source, CompletableFuture<Boolean> done,
                  java.util.concurrent.atomic.AtomicBoolean dropped) {
            this.userId = userId;
            this.source = source;
            this.done = done;
            this.dropped = dropped;
        }

        @Override
        public Receiver open(String state) {
            if (publicUrl == null) {
                throw new OAuthException("unsupported", "jllm.web.public-url is not set: no redirect URL for the web login");
            }
            Pending p = new Pending(userId, source, Instant.now().plus(PENDING_TTL), new CompletableFuture<>(), done);
            var shared = JSON.createObjectNode().put("source", source);
            if (userId != null) shared.put("userId", userId);
            // the outcome goes where the redirect landed, when that is another node
            // (none for a removed user: nothing of theirs is written to the cluster afterwards)
            done.thenAccept(ok -> {
                if (!dropped.get()) publishOutcome(state, ok);
            });
            cluster.expiring().put(PENDING + state, shared.toString(), PENDING_TTL); // unavailable: the login fails
            pending.put(state, p);
            return new Receiver() {
                @Override
                public String redirectUri() {
                    return publicUrl + CALLBACK;
                }

                @Override
                public String awaitCode(Duration timeout) {
                    try {
                        return p.code().get(timeout.toMillis(), TimeUnit.MILLISECONDS);
                    } catch (TimeoutException e) {
                        throw new OAuthException("timeout", "No login redirect received in " + timeout.toSeconds() + " s");
                    } catch (ExecutionException e) {
                        throw e.getCause() instanceof OAuthException o ? o : new OAuthException("io", "login failed");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new OAuthException("io", "interrupted", e);
                    }
                }

                @Override
                public void close() {
                    pending.remove(state);
                    try {
                        cluster.expiring().remove(PENDING + state);
                    } catch (org.kendar.llm.cluster.ClusterUnavailableException e) {
                        // it expires by itself
                    }
                }
            };
        }
    }

    private void purge() {
        Instant now = Instant.now();
        pending.entrySet().removeIf(e -> e.getValue().expires().isBefore(now));
    }

    // ---- callback

    /**
     * The redirect target. Unauthenticated route: the state is checked against the pending logins (single use,
     * expiring) and against the signed-in user of the browser. Never echoes what the server sent.
     */
    public Reply<String> callback(String state, String code, String error, Principal user) {
        purge();
        com.fasterxml.jackson.databind.JsonNode shared;
        try {
            shared = state == null ? null : cluster.expiring().take(PENDING + state).map(OAuthApi::parse).orElse(null); // single use
        } catch (org.kendar.llm.cluster.ClusterUnavailableException e) {
            log.warn("Login callback not handled: {}", e.getMessage());
            return page(503, "The login cannot be completed now. Start it again in a minute.");
        }
        if (shared == null) return page(400, "This login link is unknown, already used or expired.");
        String owner = shared.hasNonNull("userId") ? shared.get("userId").asText() : null;
        String source = shared.path("source").asText();
        String who = user == null ? null : user.id();
        Pending local = pending.remove(state);
        if (owner != null && !owner.equals(who)) {
            deliver(state, local, null, "access_denied:callback from another user");
            return page(403, "This login was started by another user. Sign in as that user and"
                    + " start it again.");
        }
        if (error != null) {
            deliver(state, local, null, error + ":");
            return page(200, "The login to " + source + " was not completed. You can close this tab.");
        }
        if (code == null || code.isBlank()) {
            deliver(state, local, null, "invalid_response:no code");
            return page(400, "No code received. You can close this tab.");
        }
        deliver(state, local, code, null);
        // the exchange runs on the login's thread, here or on another node: wait for it to tell the user the result
        boolean ok = local != null ? localOutcome(local) : sharedOutcome(state);
        return page(200, ok ? "Connected to " + source + ". You can close this tab."
                : "The login to " + source + " did not succeed. The chat shows the result; you can close this tab.");
    }

    /** Hands the code (or the error {@code code:message}) to the waiting login: here, or on its node by a signal. */
    private void deliver(String state, Pending local, String code, String error) {
        if (local != null) {
            complete(local, code, error);
            return;
        }
        var msg = JSON.createObjectNode().put("state", state);
        if (code != null) msg.put("code", code);
        if (error != null) msg.put("error", error);
        try {
            cluster.signals().publish(CALLBACK_SIGNAL, msg.toString());
        } catch (org.kendar.llm.cluster.ClusterUnavailableException e) {
            log.warn("Login redirect not handed to its node: {}", e.getMessage());
        }
    }

    private static void complete(Pending p, String code, String error) {
        if (code != null) {
            p.code().complete(code);
            return;
        }
        int colon = error.indexOf(':');
        String c = colon < 0 ? error : error.substring(0, colon);
        String m = colon < 0 || colon == error.length() - 1 ? null : error.substring(colon + 1);
        p.code().completeExceptionally(new OAuthException(c, m));
    }

    /** A redirect that reached another node, for a login of this node. */
    private void redirected(String payload) {
        var msg = parse(payload);
        if (msg == null) return;
        Pending p = pending.remove(msg.path("state").asText());
        if (p == null) return; // not ours
        complete(p, msg.hasNonNull("code") ? msg.get("code").asText() : null,
                msg.hasNonNull("error") ? msg.get("error").asText() : "invalid_response:no code");
    }

    private void publishOutcome(String state, boolean ok) {
        try {
            cluster.expiring().put(OUTCOME + state, Boolean.toString(ok), Duration.ofMinutes(2));
        } catch (org.kendar.llm.cluster.ClusterUnavailableException e) {
            // the other node's page says it did not succeed; the chat shows the real outcome
        }
    }

    private static boolean localOutcome(Pending p) {
        try {
            return p.outcome().get(OUTCOME_WAIT.toSeconds(), TimeUnit.SECONDS);
        } catch (TimeoutException | ExecutionException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private boolean sharedOutcome(String state) {
        long end = System.nanoTime() + OUTCOME_WAIT.toNanos();
        while (System.nanoTime() < end) {
            try {
                var v = cluster.expiring().take(OUTCOME + state);
                if (v.isPresent()) return Boolean.parseBoolean(v.get());
                Thread.sleep(200);
            } catch (org.kendar.llm.cluster.ClusterUnavailableException e) {
                return false;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    private static com.fasterxml.jackson.databind.JsonNode parse(String json) {
        try {
            return JSON.readTree(json);
        } catch (java.io.IOException e) {
            return null; // unreadable: treated as unknown
        }
    }

    private static Reply<String> page(int status, String text) {
        String safe = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        return Reply.status(status, "<!doctype html><meta charset=\"utf-8\"><title>jllm</title><p>" + safe + "</p>")
                .header("Content-Type", "text/html").header("Cache-Control", "no-store")
                .header("Referrer-Policy", "no-referrer");
    }

    // ---- list and logout

    /** The OAuth sources this user can see, with their own state. Never a token. */
    public Map<String, Object> list(Principal user) {
        if (user == null) throw new ApiException(401, "Sign in first");
        List<Map<String, Object>> out = new ArrayList<>();
        for (String source : harness.auth().oauth().names()) {
            boolean perUser = harness.auth().oauth().perUser(source);
            boolean service = harness.auth().oauth().serviceAccount(source);
            if (!perUser && !user.admin() && !service) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("source", source);
            m.put("perUser", perUser);
            m.put("serviceAccount", service);
            var plugin = harness.auth().oauth().plugin(source);
            if (plugin != null) {
                boolean token = plugin.connection().kind() == org.kendar.llm.harness.plugin.UserConnection.Kind.TOKEN;
                m.put("plugin", plugin.pluginId());
                m.put("label", plugin.connection().label());
                m.put("kind", token ? "token" : "oauth");
                if (token) m.put("canSetToken", true); // the shared ones are listed to the administrator only
            }
            String kind = harness.auth().oauth().providerKind(source);
            if (kind != null) {
                m.put("kind", kind);
                if (user.admin()) {
                    m.put("sharedState", harness.auth().oauth().sharedState(source));
                    m.put("sharedServiceAccount", harness.auth().oauth().sharedServiceAccount(source));
                } else {
                    m.put("usesSharedCredential", harness.auth().oauth().usesSharedCredential(source, principals.apply(user.id())));
                }
                var settings = harness.providers().find(harness.auth().oauth().providerName(source));
                boolean provisioned = settings != null && settings.isProvisioned();
                if ("token".equals(kind)) m.put("canSetToken", mayOwn(user) && !provisioned);
                if (provisioned) {
                    m.put("provisioned", true);
                    liteLlm.spend(user.id()).ifPresent(sp -> {
                        Map<String, Object> budget = new LinkedHashMap<>();
                        budget.put("spent", sp.spend());
                        budget.put("max", sp.maxBudget());
                        budget.put("remaining", sp.maxBudget() == null ? null : Math.max(0, sp.maxBudget() - sp.spend()));
                        budget.put("resetsAt", sp.resetsAt() == null ? null : sp.resetsAt().toString());
                        m.put("budget", budget);
                    });
                }
            }
            if (!service) {
                Optional<OAuthToken> t = harness.auth().tokenStore().get(perUser ? user.id() : null, source);
                m.put("connected", t.isPresent());
                t.filter(x -> x.expiresAt() != 0).ifPresent(x -> m.put("expiresAt", x.expiresAt()));
                if (perUser && user.admin() && plugin == null) {
                    m.put("sharedConnected", harness.auth().tokenStore().get(null, source).isPresent());
                }
            }
            out.add(m);
        }
        return Map.of("sources", out, "store", harness.auth().tokenStore().describe());
    }

    private boolean mayOwn(Principal user) {
        return user.admin() || mayOwnProviderKey.test(user.id());
    }

    /** Refuses a key for an unknown source, one that takes no key, or a provider key the user may not enter. */
    private void checkTakesKey(String source, Principal user) {
        var plugin = harness.auth().oauth().plugin(source);
        if (plugin != null && plugin.oauth() == null) return;
        if (!"token".equals(harness.auth().oauth().providerKind(source))) {
            throw new ApiException(404, source + " does not take a key");
        }
        if (!mayOwn(user)) throw new ApiException(403, "Your role cannot enter its own provider key");
        var settings = harness.providers().find(harness.auth().oauth().providerName(source));
        if (settings != null && settings.isProvisioned()) {
            throw new ApiException(403, "The key of this provider is made by the server: it cannot be entered");
        }
    }

    /**
     * {@code PUT /api/oauth/{source}/token}: stores the key of the signed-in user for a provider or a plugin
     * connection. Write-only: the key is never echoed, logged or listed.
     *
     * @param shared the key of a plugin connection every user shares; administrator only
     */
    public void setToken(String source, String key, Boolean shared, Principal user) {
        if (user == null) throw new ApiException(401, "Sign in first");
        checkTakesKey(source, user);
        boolean provider = harness.auth().oauth().isProvider(source);
        if (provider && Boolean.TRUE.equals(shared)) throw new ApiException(400, source + " has no shared key to enter here");
        String owner = keyFor(user, source, Boolean.TRUE.equals(shared));
        if (key == null || key.isBlank()) throw new ApiException(400, "No key given");
        if (key.length() > 4096 || key.chars().anyMatch(Character::isISOControl)) throw new ApiException(400, "Not a valid key");
        harness.auth().saveLogin(owner, source, ProviderTokenLogin.token(key.strip()));
    }

    /**
     * {@code POST /api/oauth/provider:<name>/test}: one minimal call to the provider with the credential of the user.
     * Reports only whether it worked and which credential served it ({@code user}: their own, {@code shared}: the
     * shared login or key, {@code global}: the provider has no per-user authentication), never the key nor what the
     * provider answered. At most {@link #TEST_PER_MINUTE} calls per user and minute (429): the call costs tokens, and
     * with a shared credential it spends the shared budget.
     */
    public Map<String, Object> test(String source, Principal user) {
        if (user == null) throw new ApiException(401, "Sign in first");
        String name = harness.auth().oauth().providerName(source);
        if (name == null) throw new ApiException(404, "Unknown provider source " + source);
        throttleTest(user.id());
        Map<String, Object> out = new LinkedHashMap<>();
        var settings = harness.providers().find(name);
        if (settings != null) {
            var state = harness.providers().stateOf(settings, principals.apply(user.id()));
            out.put("credential", switch (state) {
                case CONNECTED -> "user";
                case SHARED_KEY -> "shared";
                case GLOBAL_KEY -> "global";
                case NOT_CONNECTED -> "none";
            });
        }
        try {
            CallerScope.run(principals.apply(user.id()),
                    () -> harness.providers().client(name).simpleComplete(null, "Reply with OK.", "ping", 8));
            out.put("ok", true);
        } catch (SharedCredentialUnavailableException e) {
            out.put("ok", false);
            out.put("message", e.getMessage());
        } catch (LoginRequiredException e) {
            out.put("ok", false);
            out.put("message", "Not connected: no key or login stored for " + name);
        } catch (RuntimeException e) { // boundary: the provider call failed: the user is told it did, never why in detail
            log.debug("Test call to provider {} failed: {}", name, e.getClass().getSimpleName());
            out.put("ok", false);
            out.put("message", "The provider did not accept the call (" + e.getClass().getSimpleName() + ")");
        }
        return out;
    }

    public static final int TEST_PER_MINUTE = 5;

    /** At most {@link #TEST_PER_MINUTE} per user in a minute that starts with the first call, over the cluster. */
    private void throttleTest(String userId) {
        long n;
        try {
            n = cluster.counters().add(TESTS + userId, 1, Duration.ofMinutes(1));
        } catch (org.kendar.llm.cluster.ClusterUnavailableException e) {
            cluster.failOpen("Provider test call limit", e);
            return;
        }
        if (n > TEST_PER_MINUTE) throw new ApiException(429, "Too many test calls; try again in a minute");
    }

    public void logout(String source, Boolean shared, Principal user) {
        if (user == null) throw new ApiException(401, "Sign in first");
        harness.auth().logout(keyFor(user, source, Boolean.TRUE.equals(shared)), source);
    }

    // ---- a removed user

    /**
     * Step of the user clean-up: the user's logins in progress stop on every node without storing a token, and the
     * cluster forgets their handshakes, running slots and test-call counter.
     *
     * @throws org.kendar.llm.cluster.ClusterUnavailableException when the cluster backend does not answer (the logins
     *                                                            of this node are stopped all the same)
     */
    public void forgetUser(String userId) {
        dropLocal(userId);
        cluster.signals().publish(FORGET_SIGNAL, userId);
        cluster.expiring().removePrefix(RUNNING + userId + "/");
        cluster.counters().remove(TESTS + userId);
        for (String k : cluster.expiring().keys(PENDING, 10_000)) {
            var v = cluster.expiring().get(k).map(OAuthApi::parse).orElse(null);
            if (v != null && userId.equals(v.path("userId").asText(null))) cluster.expiring().remove(k);
        }
    }

    /** Stops this node's logins of the user: the waiting ones fail, a token that arrives is not stored. */
    private void dropLocal(String userId) {
        for (Running r : running.values()) {
            if (!userId.equals(r.key())) continue;
            synchronized (r.dropped()) {
                r.dropped().set(true);
            }
            r.thread().interrupt();
        }
        pending.entrySet().removeIf(e -> {
            if (!userId.equals(e.getValue().userId())) return false;
            e.getValue().code().completeExceptionally(new OAuthException("access_denied", "the user was removed"));
            return true;
        });
    }
}
