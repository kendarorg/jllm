package org.kendar.llm.web.commons;

import org.kendar.llm.harness.identity.ChatAccess;
import org.kendar.llm.harness.identity.Principal;
import org.kendar.llm.harness.session.ChatSessionService;
import org.kendar.llm.web.commons.limits.RateLimits;

import java.util.Locale;
import java.util.Set;

/**
 * Who may call what. Every {@code /api/**} call except the open ones needs a signed-in user (401 otherwise). A chat
 * the user may not see answers 404, as if it did not exist. {@code /api/admin/**} needs an admin (403 otherwise).
 * A pure function of its inputs: the framework looks the user up and applies the verdict.
 */
public final class Gate {

    /**
     * Open on the common API: the command list adapts to the caller, signed in or not; the liveness and readiness
     * probes (no user, no default-password gate).
     */
    private static final Set<String> OPEN = Set.of("/api/chat/commands", "/api/health/live", "/api/health/ready",
            "/api/legal", MaintenanceState.PUBLIC_PATH);

    /**
     * The verdict: allowed (status 0), or the status and message to answer. A 429 also names the {@code limit} hit
     * and the seconds to {@code retryAfter} (0: waiting does not help).
     */
    public record Decision(int status, String message, String limit, long retryAfter) {
        public static final Decision ALLOW = new Decision(0, null, null, 0);

        public Decision(int status, String message) {
            this(status, message, null, 0);
        }

        /** The 429 of a limit hit: {@code {error:"rate_limited", limit, retryAfter}}. */
        public static Decision limited(RateLimits.Refusal r) {
            return new Decision(429, RATE_LIMITED, r.limit(), r.retryAfter());
        }

        /** The 503 of the maintenance mode: {@code {error:"maintenance", retryAfter}} and {@code Retry-After}. */
        public static Decision maintenance() {
            return new Decision(503, MAINTENANCE, null, MaintenanceState.RETRY_AFTER_SECONDS);
        }

        public boolean allowed() {
            return status == 0;
        }
    }

    /** The {@code error} of every 503 of the maintenance mode. */
    public static final String MAINTENANCE = "maintenance";

    /** The {@code error} of every 429 of a limit. */
    public static final String RATE_LIMITED = "rate_limited";

    private final WebAuthentication authentication;
    private final ChatAccess access;
    private final ChatSessionService sessions;
    private final RateLimits limits;
    private final MaintenanceState maintenance;
    private volatile UserActivity activity;
    private volatile org.kendar.llm.web.commons.legal.LegalApi legal;

    /** Legal acceptance (opt-in): a user who has not accepted the current text gets 403 on everything but the accept screen. */
    public Gate legal(org.kendar.llm.web.commons.legal.LegalApi legal) {
        this.legal = legal;
        return this;
    }

    /** Records the last request of each signed-in user (the admin list of active users). */
    public Gate activity(UserActivity activity) {
        this.activity = activity;
        return this;
    }

    /**
     * @param limits      the per user limits; the requests of a signed-in user count against {@code requestsPerMinute}
     * @param maintenance while it is active only administrators pass (503 and {@code Retry-After} for the others)
     */
    public Gate(WebAuthentication authentication, ChatAccess access, ChatSessionService sessions, RateLimits limits,
                MaintenanceState maintenance) {
        this.maintenance = maintenance;
        this.authentication = authentication;
        this.access = access;
        this.sessions = sessions;
        this.limits = limits;
    }

    /**
     * Whether the path is outside the gate: no user needs to be looked up. {@code path} is the request path without
     * the context path. Fails closed: only the explicitly open API paths and well-formed paths outside {@code /api}
     * (the static content) are open; anything malformed (dot segments, empty segments, {@code ;}, {@code %},
     * backslash) or that cannot be classified needs a signed-in user.
     */
    public boolean isOpen(String path) {
        if (path == null || !wellFormed(path)) return false;
        if (OPEN.contains(path) || authentication.openPaths().contains(path)) return true;
        String lower = path.toLowerCase(Locale.ROOT);
        return !(lower.equals("/api") || lower.startsWith("/api/"));
    }

    private static boolean wellFormed(String path) {
        if (!path.startsWith("/")) return false;
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c == ';' || c == '%' || c == '\\' || c < 0x20) return false;
        }
        for (String segment : path.substring(1).split("/", -1)) {
            if (segment.equals(".") || segment.equals("..")) return false;
        }
        return !path.contains("//");
    }

    /** The verdict for a call to {@code path} by {@code user} (null = nobody signed in); chat ownership is {@link #decideChat}. */
    public Decision decide(String path, Principal user) {
        if (isOpen(path)) return Decision.ALLOW;
        if (user == null) return new Decision(401, "Sign in first");
        UserActivity a = activity;
        if (a != null) a.touch(user.id());
        if (maintenance.active() && !user.admin()) return Decision.maintenance();
        var l = legal;
        if (l != null && !isLegalPath(path) && !path.startsWith("/api/auth/") && l.required(user)) {
            return new Decision(403, org.kendar.llm.web.commons.legal.LegalApi.REQUIRED);
        }
        var refusal = limits.request(user.id());
        return refusal == null ? Decision.ALLOW : Decision.limited(refusal);
    }

    /** The verdict for a call on the chat the framework matched as {@code chatId}: 404 unless {@code user} may see it. */
    private static boolean isLegalPath(String path) {
        return org.kendar.llm.web.commons.legal.LegalApi.PATHS.contains(path);
    }

    public Decision decideChat(Principal user, String chatId) {
        if (user == null) return new Decision(401, "Sign in first");
        if (!canSee(user, chatId)) return new Decision(404, "Unknown chat " + chatId);
        return Decision.ALLOW;
    }

    /** The verdict for a call under {@code /api/admin/}. */
    public Decision decideAdmin(Principal user) {
        if (user == null) return new Decision(401, "Sign in first");
        if (!user.admin()) return new Decision(403, "Admins only");
        return Decision.ALLOW;
    }

    private boolean canSee(Principal user, String chatId) {
        return sessions.find(chatId).map(chat -> access.canSee(user, chat)).orElse(false);
    }
}
