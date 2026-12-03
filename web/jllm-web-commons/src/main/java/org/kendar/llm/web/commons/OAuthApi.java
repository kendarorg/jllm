package org.kendar.llm.web.commons;

import org.kendar.llm.harness.identity.Principal;

import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.auth.FileTokenStore;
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
 * OAuth logins of REST APIs and MCP servers through the browser, with the redirect sent to this server:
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

    /** One login waiting for its redirect. */
    private record Pending(String userId, String source, Instant expires, CompletableFuture<String> code,
                           CompletableFuture<Boolean> outcome) {
    }

    private final AgentHarness harness;
    private final String publicUrl;
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();
    private final Map<String, Thread> running = new ConcurrentHashMap<>();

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
     */
    public OAuthApi(AgentHarness harness, JllmProperties props, Predicate<String> mayOwnProviderKey,
                    org.kendar.llm.web.commons.admin.LiteLlmKeys liteLlm) {
        this.liteLlm = liteLlm;
        this.harness = harness;
        this.mayOwnProviderKey = mayOwnProviderKey;
        String url = props.web() == null ? null : props.web().publicUrl();
        this.publicUrl = url == null || url.isBlank() ? null : url.strip().replaceAll("/+$", "");
    }

    /**
     * Refuses to start, naming the source, when a per-user source cannot work: tokens of several users in an
     * unencrypted store, or an authorization code login without a public URL to redirect to.
     */
    public void check() {
        if (!harness.auth().multiUser()) {
            harness.commands().webLogin(this::startFromChat);
            return;
        }
        for (String source : harness.auth().oauth().names()) {
            if (!harness.auth().oauth().perUser(source)) continue;
            if (harness.auth().tokenStore() instanceof FileTokenStore f && !f.encrypted()) {
                throw new IllegalStateException(source + " keeps a token per user: set JLLM_TOKEN_KEY (32 bytes, "
                        + "base64) to encrypt the token files, or tokenStore.encrypt; the users' tokens must not be "
                        + "readable from backups and volumes");
            }
            if (publicUrl == null && harness.auth().oauth().needsRedirect(source)) {
                throw new IllegalStateException(source + " logs every user in through a browser redirect: set "
                        + "jllm.web.public-url (the externally visible base URL of this server)");
            }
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
        String slot = (key == null ? "-" : key) + "/" + name;
        CompletableFuture<Started> first = new CompletableFuture<>();
        CompletableFuture<Boolean> done = new CompletableFuture<>();
        Thread t = Thread.ofVirtual().name("oauth-" + name).unstarted(() -> {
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
                }, new WebTarget(userId, name, done));
                harness.auth().saveLogin(key, name, token);
                outcome = "Connected to " + name;
                ok = true;
            } catch (OAuthException e) {
                outcome = "Login to " + name + " failed (" + e.code() + ")";
            } catch (RuntimeException e) { // boundary: login thread top level: the outcome is reported to the user
                log.warn("Login to {} failed", name, e);
                outcome = "Login to " + name + " failed";
            } finally {
                running.remove(slot);
            }
            done.complete(ok);
            first.complete(new Started(null, null, outcome));
            harness.auth().loginFinished(chatId, name, ok, outcome);
        });
        if (running.putIfAbsent(slot, t) != null) {
            return new Started(null, null, "A login to " + name + " is already in progress");
        }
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

        WebTarget(String userId, String source, CompletableFuture<Boolean> done) {
            this.userId = userId;
            this.source = source;
            this.done = done;
        }

        @Override
        public Receiver open(String state) {
            if (publicUrl == null) {
                throw new OAuthException("unsupported", "jllm.web.public-url is not set: no redirect URL for the web login");
            }
            Pending p = new Pending(userId, source, Instant.now().plus(Duration.ofMinutes(10)),
                    new CompletableFuture<>(), done);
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
        Pending p = state == null ? null : pending.remove(state); // single use
        if (p == null) return page(400, "This login link is unknown, already used or expired.");
        String who = user == null ? null : user.id();
        if (p.userId() != null && !p.userId().equals(who)) {
            p.code().completeExceptionally(new OAuthException("access_denied", "callback from another user"));
            return page(403, "This login was started by another user. Sign in as that user and"
                    + " start it again.");
        }
        if (error != null) {
            p.code().completeExceptionally(new OAuthException(error, null));
            return page(200, "The login to " + p.source() + " was not completed. You can close this tab.");
        }
        if (code == null || code.isBlank()) {
            p.code().completeExceptionally(new OAuthException("invalid_response", "no code"));
            return page(400, "No code received. You can close this tab.");
        }
        p.code().complete(code);
        // the exchange runs on the login's thread: wait for it to tell the user the result
        boolean ok;
        try {
            ok = p.outcome().get(30, TimeUnit.SECONDS);
        } catch (TimeoutException | ExecutionException e) {
            ok = false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            ok = false;
        }
        return page(200, ok ? "Connected to " + p.source() + ". You can close this tab."
                : "The login to " + p.source() + " did not succeed. The chat shows the result; you can close this tab.");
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
                if (perUser && user.admin()) {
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

    /** The provider source of a per-user key, or an error: unknown source, not a key provider, or not allowed. */
    private String tokenSource(String source, Principal user) {
        if (user == null) throw new ApiException(401, "Sign in first");
        if (!"token".equals(harness.auth().oauth().providerKind(source))) {
            throw new ApiException(404, source + " does not take a key");
        }
        if (!mayOwn(user)) throw new ApiException(403, "Your role cannot enter its own provider key");
        return source;
    }

    /**
     * {@code PUT /api/oauth/provider:<name>/token}: stores the key of the signed-in user. Write-only: the key is never
     * echoed, logged or listed.
     */
    public void setToken(String source, String key, Principal user) {
        tokenSource(source, user);
        var settings = harness.providers().find(harness.auth().oauth().providerName(source));
        if (settings != null && settings.isProvisioned()) {
            throw new ApiException(403, "The key of this provider is made by the server: it cannot be entered");
        }
        if (key == null || key.isBlank()) throw new ApiException(400, "No key given");
        if (key.length() > 4096 || key.chars().anyMatch(Character::isISOControl)) throw new ApiException(400, "Not a valid key");
        harness.auth().saveLogin(user.id(), source, ProviderTokenLogin.token(key.strip()));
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
    private final Map<String, java.util.ArrayDeque<Long>> testCalls = new ConcurrentHashMap<>();

    private void throttleTest(String userId) {
        long now = System.currentTimeMillis();
        if (testCalls.size() > 10_000) testCalls.values().removeIf(q -> {
                synchronized (q) {
                    return q.isEmpty() || now - q.peekLast() > 60_000;
                }
            });
        var q = testCalls.computeIfAbsent(userId, k -> new java.util.ArrayDeque<>());
        synchronized (q) {
            while (!q.isEmpty() && now - q.peekFirst() > 60_000) q.pollFirst();
            if (q.size() >= TEST_PER_MINUTE) throw new ApiException(429, "Too many test calls; try again in a minute");
            q.addLast(now);
        }
    }

    public void logout(String source, Boolean shared, Principal user) {
        if (user == null) throw new ApiException(401, "Sign in first");
        harness.auth().logout(keyFor(user, source, Boolean.TRUE.equals(shared)), source);
    }
}
