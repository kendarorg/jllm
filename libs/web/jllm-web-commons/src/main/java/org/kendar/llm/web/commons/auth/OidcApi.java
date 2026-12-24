package org.kendar.llm.web.commons.auth;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.audit.AuditWriteException;
import org.kendar.llm.harness.hooks.HookContext;
import org.kendar.llm.harness.hooks.HookResult;
import org.kendar.llm.harness.identity.LoginSessionRepository;
import org.kendar.llm.harness.identity.UnknownRoleException;
import org.kendar.llm.harness.identity.User;
import org.kendar.llm.harness.identity.UserRepository;
import org.kendar.llm.web.commons.CookieOut;
import org.kendar.llm.web.commons.Cookies;
import org.kendar.llm.web.commons.Reply;
import org.kendar.llm.web.commons.users.Permissions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

/**
 * Sign-in through an OpenID Connect identity provider (authorization code flow with PKCE), ending in the same session
 * cookie as the password login:
 * <ul>
 *   <li>{@code GET /api/auth/config}: what the sign-in page offers; open;</li>
 *   <li>{@code GET /auth/oidc/login}: redirects to the provider;</li>
 *   <li>{@code GET /auth/oidc/callback}: where the provider sends the browser back.</li>
 * </ul>
 * The state is single-use, expires after 10 minutes and is bound to the browser by a cookie. A failure redirects to
 * {@code <public url>/?authError=<code>} with a code of {@link OidcException#CODES}; nothing the provider said is repeated.
 * <p>
 * With the role mapping enabled ({@link RoleMappingSettings}) the groups of the verified ID token pick the role of the
 * user at every sign-in through the provider ({@link RoleMapper}): a new user is created with it, an existing user
 * gets it, whether or not the user also has a password. A password sign-in never runs the mapping, so the break-glass
 * admin keeps its role as long as it signs in with its password. The last admin is never demoted. Each change is
 * logged and raised as
 * {@link org.kendar.llm.harness.hooks.HookEvent#ROLE_CHANGED}. With the mapping off no claim is read and no role set.
 */
public class OidcApi {

    private static final Logger log = LoggerFactory.getLogger(OidcApi.class);
    public static final String LOGIN = "/auth/oidc/login";
    public static final String CALLBACK = "/auth/oidc/callback";
    public static final String BINDING_COOKIE = "jllm_oidc";
    static final Duration TTL = Duration.ofMinutes(10);
    private static final SecureRandom RANDOM = new SecureRandom();

    /** Prefix of a pending sign-in in the cluster's expiring store; the key ends with the state. */
    static final String PENDING = "oidc:pending:";

    private final OidcProperties props;
    private final OidcClient client;
    private final UserRepository users;
    private final LoginSessionRepository sessions;
    private final LoginThrottle throttle;
    private final RoleMappingSettings mapping;
    private final Permissions permissions;
    private final Function<HookContext, HookResult> hooks;
    private final Duration sessionMaxAge;
    private final Clock clock;
    private final org.kendar.llm.web.commons.admin.LiteLlmKeys liteLlm;
    private final org.kendar.llm.cluster.Cluster cluster;
    private volatile org.kendar.llm.web.commons.DisabledUsers disabled = org.kendar.llm.web.commons.DisabledUsers.none();
    private volatile String abuseContact;
    private final Object provisionLock = new Object();

    /**
     * The abuse contact as a link: an email address becomes {@code mailto:}; only {@code https:}, {@code http:} and
     * {@code mailto:} are accepted (it is put in a page link).
     *
     * @throws IllegalArgumentException when it is anything else, or longer than 200 characters
     */
    public static String normalizeContact(String contact) {
        if (contact == null || contact.isBlank()) return null;
        String c = contact.strip();
        String lower = c.toLowerCase(Locale.ROOT);
        if (c.length() > 200 || c.chars().anyMatch(ch -> ch < 0x20 || ch == '"' || ch == '<' || ch == '>' || ch == ' ')) {
            throw new IllegalArgumentException("jllm.web.abuseContact must be one link or email address of at most 200 characters");
        }
        if (lower.startsWith("https://") || lower.startsWith("http://") || lower.startsWith("mailto:")) return c;
        if (c.matches("[^@/:]+@[^@/:]+")) return "mailto:" + c;
        throw new IllegalArgumentException("jllm.web.abuseContact must be an https: or mailto: link or an email address");
    }

    /** A disabled user is refused at sign-in (code {@code disabled}). */
    public OidcApi disabledUsers(org.kendar.llm.web.commons.DisabledUsers disabled) {
        this.disabled = disabled == null ? org.kendar.llm.web.commons.DisabledUsers.none() : disabled;
        return this;
    }

    /** {@code jllm.web.abuseContact}, shown by the sign-in page and the footer ({@code /api/auth/config}). */
    public OidcApi abuseContact(String contact) {
        this.abuseContact = normalizeContact(contact);
        return this;
    }

    /**
     * @param mapping     the role mapping options
     * @param permissions the roles, whose {@code idp} settings the mapping reads
     * @param hooks       where role changes are raised ({@link HookContext#roleChanged})
     * @param sessionMaxAge absolute lifetime of a session; the role mapping's {@code maxAge}, when shorter, wins
     * @param cluster     where the pending sign-ins wait for their callback, which may reach any node
     */
    public OidcApi(OidcProperties props, OidcClient client, UserRepository users,
                   LoginSessionRepository sessions, LoginThrottle throttle, RoleMappingSettings mapping,
                   Permissions permissions, Function<HookContext, HookResult> hooks, Duration sessionMaxAge, Clock clock,
                   org.kendar.llm.web.commons.admin.LiteLlmKeys liteLlm, org.kendar.llm.cluster.Cluster cluster) {
        this.liteLlm = liteLlm;
        this.cluster = cluster;
        this.sessionMaxAge = sessionMaxAge;
        this.props = props;
        this.client = client;
        this.users = users;
        this.sessions = sessions;
        this.throttle = throttle;
        this.mapping = mapping;
        this.permissions = permissions;
        this.hooks = hooks;
        this.clock = clock;
    }

    public Map<String, Object> config() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("password", props.passwordEnabled());
        if (props.oidcEnabled()) {
            out.put("oidc", Map.of("name", props.oidc().nameOrDefault(), "loginUrl", LOGIN));
        }
        if (abuseContact != null) out.put("abuseContact", abuseContact);
        return out;
    }

    /**
     * Redirects (302) to the provider and sets the cookie that binds the state to this browser.
     *
     * @param remoteAddress the caller's address, for the lock
     * @param secure        whether the request came over HTTPS
     */
    public Reply<Void> login(String remoteAddress, boolean secure) {
        if (!props.oidcEnabled()) return Reply.empty(404);
        if (throttle.lockedFor(key(remoteAddress)) > 0) return Reply.empty(429);
        String state = random(24);
        String nonce = random(24);
        String verifier = random(48);
        String binding = random(24);
        String url;
        try {
            url = client.authorizationUrl(state, nonce, challenge(verifier));
        } catch (IOException e) {
            log.warn("OIDC discovery failed: {}", e.toString());
            return Reply.empty(502);
        }
        ObjectNode p = JsonNodeFactory.instance.objectNode().put("verifier", verifier).put("nonce", nonce)
                .put("binding", binding);
        try {
            cluster.expiring().put(PENDING + state, p.toString(), TTL);
        } catch (org.kendar.llm.cluster.ClusterUnavailableException e) {
            log.warn("OIDC sign-in not started: {}", e.getMessage());
            return Reply.empty(503);
        }
        return Reply.empty(302).header("Location", url).cookie(bindingCookie(binding, TTL.toSeconds(), secure));
    }

    /**
     * Where the provider sends the browser back: a redirect to the web UI with the session cookie, or with
     * {@code ?authError=<code>}.
     *
     * @param cookies the request's cookies, holding the binding of the state
     */
    public Reply<Void> callback(String code, String state, String error, Cookies cookies, String remoteAddress,
                                boolean secure) {
        if (!props.oidcEnabled()) return Reply.empty(404);
        String key = key(remoteAddress);
        if (throttle.begin(key) > 0) {
            audit("anonymous", "auth.signin.failed", null, "oidc, locked, from " + remoteAddress);
            return failure("denied", secure);
        }
        com.fasterxml.jackson.databind.JsonNode p;
        try {
            p = state == null ? null : cluster.expiring().take(PENDING + state) // single use, whatever follows
                    .map(OidcApi::parse).orElse(null);
        } catch (org.kendar.llm.cluster.ClusterUnavailableException e) {
            log.warn("OIDC sign-in failed: {}", e.getMessage());
            return failure("unavailable", secure);
        }
        try {
            if (p == null) throw new OidcException("expired", "Unknown or old state");
            String bound = bindingOf(cookies);
            if (bound == null || !MessageDigest.isEqual(bound.getBytes(StandardCharsets.UTF_8),
                    p.path("binding").asText().getBytes(StandardCharsets.UTF_8))) {
                throw new OidcException("denied", "State not bound to this browser");
            }
            if (error != null) throw new OidcException("denied", "The provider refused: " + error.length() + " chars");
            if (code == null || code.isBlank()) throw new OidcException("denied", "No code");
            RoleMappingOptions options = mapping.current();
            OidcClient.Identity id = client.exchange(code, p.path("verifier").asText(), p.path("nonce").asText(),
                    options.enabled() ? options.claim() : null);
            User user;
            Instant notAfter = clock.instant().plus(sessionMaxAge);
            if (options.enabled()) {
                RoleMapper.Decision d = decide(options, id);
                user = mapRole(resolve(id, d, options), d, options);
                if (options.maxAge() != null && options.maxAge().compareTo(sessionMaxAge) < 0) {
                    notAfter = clock.instant().plus(options.maxAge());
                }
            } else {
                user = resolve(id, null, options);
            }
            if (disabled.isDisabled(user.id())) throw new OidcException("disabled", "User " + user.id() + " is disabled");
            throttle.success(key);
            liteLlm.signedIn(user); // best effort: never fails the sign-in
            String token = sessions.create(user.id(), notAfter);
            try {
                audit(user.id(), "auth.signin", user.id(), "oidc, from " + remoteAddress);
            } catch (AuditWriteException e) { // not recorded: no session
                sessions.revoke(token);
                throw e;
            }
            return Reply.empty(302).header("Location", client.basePath() + "/")
                    .cookie(AuthApi.sessionCookie(token, Math.min(LoginSessionRepository.TTL.toSeconds(),
                            Duration.between(clock.instant(), notAfter).toSeconds()), secure))
                    .cookie(bindingCookie("", 0, secure));
        } catch (OidcException e) {
            throttle.failure(key);
            log.warn("OIDC sign-in refused ({}): {}", e.code(), e.getMessage());
            audit("anonymous", "auth.signin.failed", null, "oidc, " + e.code() + ", from " + remoteAddress);
            return failure(e.code(), secure);
        }
    }

    // ---- role mapping

    /** The role the groups give; the groups are logged when they cannot be used. */
    private RoleMapper.Decision decide(RoleMappingOptions options, OidcClient.Identity id) {
        OidcClient.Groups g = id.groups();
        switch (g.status()) {
            case PRESENT, NOT_READ -> {
            }
            case OVERAGE -> log.warn("OIDC claim truncated: the token of {} has _claim_names/_claim_sources instead of "
                    + "'{}' (Entra ID group overage); groups are not fetched, onNoMatch applies", id.subject(),
                    options.claim());
            case MISSING -> log.warn("OIDC claim '{}' missing from the ID token of {}; claims seen: {}", options.claim(),
                    id.subject(), g.claimKeys());
            case OVERSIZED -> log.warn("OIDC claim '{}' of {} has over {} groups or a group over {} characters: not used",
                    options.claim(), id.subject(), OidcClient.MAX_GROUPS, OidcClient.MAX_GROUP_LENGTH);
            case INVALID -> log.warn("OIDC claim '{}' of {} is neither a string array nor a string: not used",
                    options.claim(), id.subject());
        }
        RoleMapper.Decision d = RoleMapper.decide(options, permissions.roles(), g.values());
        d.notes().forEach(n -> log.warn("Role mapping: {}", n));
        d.matches().stream().filter(m -> m.skipped() != null).forEach(m -> log.warn(
                "Role mapping: role {} matched group {} of {} but was ignored: {}", m.role(), m.group(), id.subject(),
                m.skipped()));
        return d;
    }

    /** Applies the decision to the user who signed in through the provider, with or without a password. */
    private User mapRole(User user, RoleMapper.Decision d, RoleMappingOptions options) throws OidcException {
        String target = d.role();
        if (target == null) {
            switch (options.onNoMatch()) {
                case KEEP -> {
                    return user;
                }
                case REFUSE -> throw new OidcException("no_role", "No role matches the groups of " + user.id());
                case DEFAULT -> {
                    target = mapping.defaultRole();
                    if (target == null) {
                        log.warn("Role mapping: no match for {} and no default role: role {} kept", user.id(),
                                user.role());
                        return user;
                    }
                }
            }
        }
        if (target.equals(user.role())) return user;
        if (user.admin() && users.all().stream().filter(User::admin).count() <= 1) {
            log.warn("Role mapping: {} is the last admin and keeps the admin role (the mapping gave {})", user.id(),
                    target);
            return user;
        }
        User updated;
        try {
            updated = users.setRole(user.id(), target);
        } catch (UnknownRoleException e) {
            log.warn("Role mapping: role {} for {} does not exist: role {} kept", target, user.id(), user.role());
            return user;
        }
        roleChanged(user.id(), user.role(), target, d.group(), d.matched() ? "matched" : "no_match");
        liteLlm.roleChanged(updated);
        return updated;
    }

    private void audit(String actor, String action, String target, String detail) {
        org.kendar.llm.web.commons.admin.AdminAudit.raise(hooks, actor, action, target, detail);
    }

    /** Logs the change and raises it to the hooks (an audit trail). */
    private void roleChanged(String user, String from, String to, String group, String reason) {
        log.info("Role mapping: role of {} changed from {} to {} (group {}, {})", user, from, to, group, reason);
        ObjectNode change = JsonNodeFactory.instance.objectNode();
        change.put("user", user);
        change.put("from", from);
        change.put("to", to);
        change.put("group", group);
        change.put("reason", reason);
        HookResult r;
        try {
            r = hooks.apply(HookContext.roleChanged(change, "Role of " + user + " changed from " + from + " to " + to
                    + " by the identity provider mapping"));
        } catch (RuntimeException e) { // boundary: a failing hook (not a denial) never breaks a sign-in
            log.warn("Role change hook failed: {}", e.toString());
            return;
        }
        // the change could not be recorded: the sign-in fails
        if (r != null && r.denied()) throw new AuditWriteException("Role change of " + user + " refused: " + r.denyReason());
    }

    // ---- user resolution

    /** @param d the role mapping decision; null when the mapping is off */
    private User resolve(OidcClient.Identity id, RoleMapper.Decision d, RoleMappingOptions options)
            throws OidcException {
        var linked = users.findByExternal(id.issuer(), id.subject());
        if (linked.isPresent()) return linked.get();
        String email = id.email();
        if (email == null || email.isBlank()) throw new OidcException("unknown_user", "No linked user and no email");
        if (!id.emailVerified()) throw new OidcException("email_not_verified", "Email not verified");
        List<String> allowed = props.oidc().domains();
        String domain = email.substring(email.lastIndexOf('@') + 1).toLowerCase(Locale.ROOT);
        if (!allowed.isEmpty() && !allowed.contains(domain)) {
            throw new OidcException("domain_not_allowed", "Domain " + domain);
        }
        String externalKey = UserRepository.externalKey(id.issuer(), id.subject());
        List<User> byEmail = users.findByEmail(email);
        if (!byEmail.isEmpty()) {
            if (byEmail.size() == 1 && !byEmail.get(0).external()) {
                User target = byEmail.get(0);
                if (privileged(target)) {
                    // an identity provider account with the right email must not take over an administrator
                    throw new OidcException("unknown_user", "Privileged account " + target.id()
                            + " is not linked by email: an administrator links it");
                }
                return users.setExternalId(target.id(), externalKey);
            }
            throw new OidcException("unknown_user", "Email matches no single unlinked user");
        }
        if (!props.oidc().provisioning()) throw new OidcException("unknown_user", "No user for the account");
        if (d == null) return provision(id, email, externalKey, props.oidc().defaultRole());
        if (!d.matched() && options.onNoMatch() == RoleMappingOptions.OnNoMatch.REFUSE) {
            throw new OidcException("no_role", "No role matches the groups of a new account");
        }
        String role = d.matched() ? d.role() : props.oidc().defaultRole();
        User created = provision(id, email, externalKey, role);
        roleChanged(created.id(), null, role, d.group(), d.matched() ? "provisioned" : "provisioned_default");
        return created;
    }

    /** The accounts that are never linked to an identity provider account by their email: admins, unattended roles. */
    private boolean privileged(User user) {
        return user.admin() || permissions.role(user.role()).map(r -> r.unattended()).orElse(false);
    }

    private User provision(OidcClient.Identity id, String email, String externalKey, String role)
            throws OidcException {
        String base = sanitize(email.substring(0, Math.max(0, email.lastIndexOf('@'))));
        String name = id.name() == null || id.name().isBlank() ? null : id.name().strip();
        synchronized (provisionLock) { // the cap counts and creates in one step
            int cap = props.oidc().userCap();
            if (cap > 0 && users.all().size() >= cap) {
                audit("anonymous", "auth.provision.refused", null, "oidc, user cap " + cap + " reached");
                throw new OidcException("user_limit", "The instance has " + cap + " users already");
            }
            for (int n = 1; n < 1000; n++) {
                String suffix = n == 1 ? "" : "-" + n;
                String candidate = base.substring(0, Math.min(base.length(), 64 - suffix.length())) + suffix;
                if (users.exists(candidate)) continue;
                try {
                    User created = users.createExternal(candidate, name == null ? candidate : name, role, email, externalKey);
                    int days = props.oidc().expiryDays();
                    if (days > 0) {
                        Instant end = clock.instant().plus(Duration.ofDays(days));
                        created = users.setExpiry(created.id(), end);
                        audit("system", "user.expiry", created.id(), "auto-provisioned, expires at " + end);
                    }
                    return created;
                } catch (IllegalStateException taken) {
                    // created meanwhile: try the next id
                }
            }
        }
        throw new OidcException("unknown_user", "No free id for " + base);
    }

    /** Lowercase; anything outside {@code [a-z0-9_-]} becomes {@code -}; at most 64 characters; never empty. */
    static String sanitize(String local) {
        String s = local.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]", "-");
        if (s.length() > 64) s = s.substring(0, 64);
        return s.isEmpty() ? "user" : s;
    }

    // ---- helpers

    /** Failed callbacks per address: five lock the address, for the login and the callback alike. */
    private static String key(String remoteAddress) {
        return "oidc:" + remoteAddress;
    }

    private static com.fasterxml.jackson.databind.JsonNode parse(String json) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().readTree(json);
        } catch (IOException e) {
            return null; // unreadable: treated as unknown
        }
    }

    private Reply<Void> failure(String code, boolean secure) {
        return Reply.empty(302).header("Location", client.basePath() + "/?authError=" + code).cookie(bindingCookie("", 0, secure));
    }

    private static String bindingOf(Cookies cookies) {
        String v = cookies.get(BINDING_COOKIE);
        return v == null || v.isBlank() ? null : v;
    }

    /** Lax, not Strict: the callback is a cross-site top-level navigation and must carry it. */
    private CookieOut bindingCookie(String value, long maxAge, boolean secure) {
        return new CookieOut(BINDING_COOKIE, value, client.basePath() + "/auth/oidc", maxAge, true, secure, "Lax");
    }

    private static String random(int bytes) {
        byte[] b = new byte[bytes];
        RANDOM.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    static String challenge(String verifier) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(d);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
