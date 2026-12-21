package org.kendar.llm.web.commons.admin;

import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.auth.OAuthToken;
import org.kendar.llm.harness.auth.ProviderTokenLogin;
import org.kendar.llm.harness.identity.Role;
import org.kendar.llm.harness.identity.User;
import org.kendar.llm.harness.identity.UserRepository;
import org.kendar.llm.harness.llm.LiteLlmAdminClient;
import org.kendar.llm.harness.llm.LiteLlmKeyProvisioner;
import org.kendar.llm.harness.llm.LiteLlmLimits;
import org.kendar.llm.harness.llm.LiteLlmModelClient;
import org.kendar.llm.harness.llm.ProviderSettings;
import org.kendar.llm.web.commons.ApiException;
import org.kendar.llm.web.commons.users.Permissions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * The LiteLLM virtual key of every user: made in the background after the first sign-in (or when an admin creates the
 * user), brought to the
 * limits of the role when the role of the user or the limits of the role change, deleted with the user. The key is
 * stored as the credential of each provider flagged {@code provisioned} ({@code provider:<name>} token); it is never
 * shown, logged or audited. Not configured ({@link #disabled()}): every method does nothing.
 * <p>
 * Triggers other than the user delete are best effort and asynchronous: a failure is logged and audited and never
 * breaks a sign-in or a save; the user then gets the connect error until the key lands (or an admin runs the sync).
 */
public final class LiteLlmKeys {

    private static final Logger log = LoggerFactory.getLogger(LiteLlmKeys.class);
    private static final Duration SPEND_TTL = Duration.ofSeconds(30);
    private static final Duration SPEND_FAILURE_TTL = Duration.ofSeconds(10);
    private static final int BACKGROUND_QUEUE = 256;
    private static final LiteLlmKeys OFF = new LiteLlmKeys(null, null, null, null, null, null, null, null, null);

    private final AgentHarness harness;
    private final UserRepository users;
    private final Permissions permissions;
    private final LiteLlmKeyProvisioner provisioner;
    private final Function<String, Optional<LiteLlmAdminClient.SpendInfo>> spendLookup;
    private final LiteLlmLimits defaults;
    private final Clock clock;
    private final Executor background;
    private final Map<String, Object> locks = new ConcurrentHashMap<>();
    private final org.kendar.llm.cluster.Cluster cluster;
    /** How long the cluster lease of a user's sync is held at most, and waited for. */
    private static final Duration SYNC_LEASE = Duration.ofSeconds(60);
    private final Map<String, Cached> spend = new ConcurrentHashMap<>();
    private volatile Map<String, Object> lastSync;
    private final Object idle = new Object();
    private int pending;

    private record Cached(Instant at, Duration ttl, Optional<LiteLlmAdminClient.SpendInfo> info) {
    }

    /** What one user's sync did. */
    private enum Outcome {CREATED, UPDATED}

    /**
     * @param provisioner the key maker
     * @param spendLookup the spend of a user at the proxy (budget display and the reset date of a budget error)
     * @param defaults    the limits of a role without a {@code litellm} setting
     * @param background  where the key creation after a sign-in and the role-driven updates run
     * @param cluster     one sync of a user at a time over every node (two nodes would make two keys)
     */
    public LiteLlmKeys(AgentHarness harness, UserRepository users, Permissions permissions,
                       LiteLlmKeyProvisioner provisioner,
                       Function<String, Optional<LiteLlmAdminClient.SpendInfo>> spendLookup, LiteLlmLimits defaults,
                       Clock clock, Executor background, org.kendar.llm.cluster.Cluster cluster) {
        this.cluster = cluster;
        this.harness = harness;
        this.users = users;
        this.permissions = permissions;
        this.provisioner = provisioner;
        this.spendLookup = spendLookup;
        this.defaults = defaults == null ? LiteLlmLimits.NONE : defaults;
        this.clock = clock;
        this.background = background;
    }

    /** Not configured: nothing is provisioned. */
    public static LiteLlmKeys disabled() {
        return OFF;
    }

    /** Over a proxy admin client, with the background work on a bounded pool of daemon threads. */
    public static LiteLlmKeys over(AgentHarness harness, UserRepository users, Permissions permissions,
                                   LiteLlmAdminClient admin, LiteLlmLimits defaults,
                                   org.kendar.llm.cluster.Cluster cluster) {
        var thread = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(BACKGROUND_QUEUE),
                r -> {
                    Thread t = new Thread(r, "litellm-keys");
                    t.setDaemon(true);
                    return t;
                });
        return new LiteLlmKeys(harness, users, permissions, new org.kendar.llm.harness.llm.AdminLiteLlmKeyProvisioner(admin),
                admin::userInfo, defaults, Clock.systemUTC(), thread, cluster);
    }

    public boolean enabled() {
        return provisioner != null;
    }

    /** Makes the host's budget errors say when the budget resets (the proxy's reset date, cached). */
    public void installResetLookup() {
        LiteLlmModelClient.budgetResetLookup(enabled() ? u -> spend(u).map(LiteLlmAdminClient.SpendInfo::resetsAt).orElse(null)
                : null);
    }

    // ---- providers and limits

    /** The {@code provider:<name>} sources of the providers flagged {@code provisioned}. */
    public List<String> sources() {
        List<String> out = new ArrayList<>();
        if (!enabled() || harness == null) return out;
        for (String name : harness.providers().names()) {
            ProviderSettings p = harness.providers().find(name);
            if (p != null && p.isProvisioned()) out.add(p.source());
        }
        return out;
    }

    /** The limits of the role of the user: the {@code litellm} setting of the role, else the configured defaults. */
    public LiteLlmLimits limitsOf(User user) {
        Map<String, com.fasterxml.jackson.databind.JsonNode> settings = permissions.role(user.role())
                .map(Role::settings).orElse(Map.of());
        return LiteLlmLimits.of(settings, defaults);
    }

    // ---- triggers

    /**
     * A sign-in or a new user: makes the key in the background when the user has none yet; returns at once. A failure
     * (or a full queue) is logged and audited, never thrown.
     */
    public void signedIn(User user) {
        if (!enabled() || user == null) return;
        List<String> sources = sources();
        if (sources.isEmpty() || sources.stream().allMatch(s -> keyOf(user.id(), s) != null)) return;
        String actor = AdminAudit.actor();
        String id = user.id();
        submit(actor, id, "key not made at sign-in", () -> sync(user, actor));
    }

    /** Runs a task in the background; a failure of the task or a refused submission is reported, never thrown. */
    private void submit(String actor, String userId, String what, Runnable task) {
        synchronized (idle) {
            pending++;
        }
        try {
            background.execute(() -> {
                try {
                    task.run();
                } catch (RuntimeException e) { // boundary: a failing proxy never breaks the caller
                    failed(actor, userId, e, what);
                } finally {
                    done();
                }
            });
        } catch (RejectedExecutionException e) { // boundary: a full queue is a failure to report, not to throw
            done();
            failed(actor, userId, e, what);
        }
    }

    private void done() {
        synchronized (idle) {
            pending--;
            idle.notifyAll();
        }
    }

    /**
     * Waits until no background task is running or queued (tests; no polling).
     *
     * @return false when the timeout passed first
     */
    public boolean awaitIdle(Duration timeout) throws InterruptedException {
        long end = System.nanoTime() + timeout.toNanos();
        synchronized (idle) {
            while (pending > 0) {
                long left = end - System.nanoTime();
                if (left <= 0) return false;
                TimeUnit.NANOSECONDS.timedWait(idle, left);
            }
            return true;
        }
    }

    /** The role of the user changed: brings the key to the limits of the new role, in the background. */
    public void roleChanged(User user) {
        if (!enabled() || user == null || sources().isEmpty()) return;
        String actor = AdminAudit.actor();
        String id = user.id();
        submit(actor, id, "key not updated after a role change", () -> users.find(id).ifPresent(u -> sync(u, actor)));
    }

    /** The limits of the role changed: brings the key of every user of the role to them, in the background. */
    public void roleSaved(String roleName) {
        if (!enabled() || roleName == null || sources().isEmpty()) return;
        String actor = AdminAudit.actor();
        submit(actor, roleName, "role save", () -> {
            for (User u : users.all()) {
                if (!roleName.equals(u.role())) continue;
                try {
                    sync(u, actor);
                } catch (RuntimeException e) { // boundary: one user must not stop the others
                    failed(actor, u.id(), e, "key not updated after a role save");
                }
            }
        });
    }

    /** The user is deleted: removes the key at the proxy. Throws when the proxy refuses, so the delete is retried. */
    public void delete(String userId) {
        if (!enabled()) return;
        provisioner.delete(userId);
        spend.remove(userId);
        AdminAudit.emit(harness, AdminAudit.actor(), "litellm.key.delete", userId, "key deleted");
    }

    /**
     * {@code POST /api/admin/litellm/sync[?user=id]}: makes or updates the key of one user or of everybody, now. The
     * answer lists the users that failed (and why, never a key); the failures are audited.
     */
    public Map<String, Object> syncNow(String userId) {
        if (!enabled()) throw new ApiException(409, "LiteLLM is not configured (jllm.litellm.url and master-key)");
        if (sources().isEmpty()) throw new ApiException(409, "No provider is flagged provisioned");
        List<User> targets;
        if (userId != null && !userId.isBlank()) {
            targets = List.of(users.find(userId).orElseThrow(() -> new ApiException(404, "Unknown user " + userId)));
        } else {
            targets = users.all();
        }
        String actor = AdminAudit.actor();
        int created = 0;
        int updated = 0;
        List<Map<String, Object>> failures = new ArrayList<>();
        for (User u : targets) {
            try {
                if (sync(u, actor) == Outcome.CREATED) created++;
                else updated++;
            } catch (RuntimeException e) { // boundary: one user must not stop the others
                String why = failed(actor, u.id(), e, "sync");
                Map<String, Object> f = new LinkedHashMap<>();
                f.put("user", u.id());
                f.put("error", why);
                failures.add(f);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("users", targets.size());
        out.put("created", created);
        out.put("updated", updated);
        out.put("failed", failures);
        AdminAudit.emit(harness, actor, "litellm.sync", userId == null || userId.isBlank() ? "all" : userId,
                "users=" + targets.size() + " created=" + created + " updated=" + updated + " failed=" + failures.size());
        Map<String, Object> last = new LinkedHashMap<>();
        last.put("at", clock.instant().toString());
        last.putAll(out);
        lastSync = last;
        return out;
    }

    /** {@code GET /api/admin/litellm/status}: configuration and key coverage, no secret. */
    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("configured", enabled());
        if (!enabled()) return out;
        List<String> sources = sources();
        out.put("providers", sources);
        int total = 0;
        int withKey = 0;
        for (User u : users.all()) {
            total++;
            if (!sources.isEmpty() && sources.stream().anyMatch(s -> keyOf(u.id(), s) != null)) withKey++;
        }
        out.put("users", total);
        out.put("usersWithKey", withKey);
        out.put("defaultLimits", limitsView(defaults));
        out.put("lastSync", lastSync);
        return out;
    }

    private static Map<String, Object> limitsView(LiteLlmLimits l) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("max_budget", l.maxBudget());
        m.put("budget_duration", l.budgetDuration());
        m.put("rpm_limit", l.rpmLimit());
        m.put("tpm_limit", l.tpmLimit());
        m.put("models", l.models());
        m.put("team_id", l.teamId());
        return m;
    }

    // ---- display

    /** The spend and budget of the user at the proxy, cached for a short while; empty when unknown or on a failure. */
    public Optional<LiteLlmAdminClient.SpendInfo> spend(String userId) {
        if (!enabled() || userId == null) return Optional.empty();
        Instant now = clock.instant();
        Cached c = spend.get(userId);
        if (c != null && c.at().plus(c.ttl()).isAfter(now)) return c.info();
        Optional<LiteLlmAdminClient.SpendInfo> info;
        Duration ttl = SPEND_TTL;
        try {
            info = spendLookup.apply(userId);
        } catch (RuntimeException e) { // boundary: a display failure is not shown as an error
            log.debug("LiteLLM spend of {} not read: {}", userId, e.getClass().getSimpleName());
            info = Optional.empty();
            ttl = SPEND_FAILURE_TTL;
        }
        if (spend.size() > 10_000) spend.clear();
        spend.put(userId, new Cached(now, ttl, info));
        return info;
    }

    // ---- core

    /** Makes or updates the key of the user and stores it under every provisioned provider. Throws on a proxy failure. */
    private Outcome sync(User user, String actor) {
        List<String> sources = sources();
        if (sources.isEmpty()) return Outcome.UPDATED;
        String id = user.id();
        synchronized (locks.computeIfAbsent(id, k -> new Object())) {
            String lease = "litellm:sync:" + id;
            awaitLease(lease);
            try {
                return syncHeld(id, actor, sources);
            } finally {
                try {
                    cluster.locks().release(lease, cluster.nodeId());
                } catch (org.kendar.llm.cluster.ClusterUnavailableException e) {
                    log.warn("LiteLLM sync lease of {} not released (it expires in {}): {}", id, SYNC_LEASE, e.getMessage());
                }
            }
        }
    }

    /** Waits for the cluster lease of a user's sync. @throws IllegalStateException when it is not had in time */
    private void awaitLease(String lease) {
        long end = System.nanoTime() + SYNC_LEASE.toNanos();
        while (!cluster.locks().acquire(lease, cluster.nodeId(), SYNC_LEASE)) { // unavailable: the sync fails
            if (System.nanoTime() > end) throw new IllegalStateException("Another node is syncing the LiteLLM key of this user");
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while waiting to sync a LiteLLM key", e);
            }
        }
    }

    private Outcome syncHeld(String id, String actor, List<String> sources) {
        User current = users.find(id).orElse(null);
        if (current == null) return Outcome.UPDATED; // deleted meanwhile
        String existing = null;
        for (String s : sources) {
            existing = keyOf(id, s);
            if (existing != null) break;
        }
        LiteLlmLimits limits = limitsOf(current);
        LiteLlmKeyProvisioner.Provisioned p = provisioner.sync(id, current.role(), existing, limits);
        for (String s : sources) {
            if (!p.key().equals(keyOf(id, s))) {
                harness.auth().saveLogin(id, s, ProviderTokenLogin.token(p.key()));
            }
        }
        spend.remove(id);
        AdminAudit.emit(harness, actor, p.created() ? "litellm.key.create" : "litellm.key.update", id,
                "role=" + current.role() + " limits=" + limits);
        return p.created() ? Outcome.CREATED : Outcome.UPDATED;
    }

    private String keyOf(String userId, String source) {
        return harness.auth().tokenStore().get(harness.auth().loginKey(userId, source), source)
                .map(OAuthToken::access).filter(k -> !k.isBlank()).orElse(null);
    }

    /** Logs and audits a failure; returns the reason, which holds no key. */
    private String failed(String actor, String userId, RuntimeException e, String what) {
        String why = e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
        if (why.length() > 300) why = why.substring(0, 300) + "...";
        for (String s : sources()) {
            String key = keyOf(userId, s);
            if (key != null && key.length() >= 4) why = why.replace(key, "<redacted>");
        }
        log.warn("LiteLLM {} for user {}: {}", what, userId, why);
        AdminAudit.emit(harness, actor, "litellm.sync.failed", userId, what + ": " + why);
        return why;
    }
}
