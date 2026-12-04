package org.kendar.llm.web.commons.admin;

import org.kendar.llm.web.commons.auth.OidcProperties;
import org.kendar.llm.web.commons.limits.RoleLimits;
import org.kendar.llm.web.commons.users.Permissions;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Configuration that is legal but dangerous on a public instance, shown to administrators ({@code GET
 * /api/admin/warnings}, the Usage tab) and logged at startup. Evaluated at each call, so a role edit clears it.
 * Today: auto-provisioning into a role that has no limits at all (strangers could then run without any cap).
 */
public final class AdminWarnings {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AdminWarnings.class);

    private final OidcProperties auth;
    private final Supplier<String> defaultRole;
    private final Permissions permissions;

    /** @param defaultRole the current default role of the sign-in (the stored role mapping may change it) */
    public AdminWarnings(OidcProperties auth, Supplier<String> defaultRole, Permissions permissions) {
        this.auth = auth;
        this.defaultRole = defaultRole;
        this.permissions = permissions;
    }

    /** {@code [{code, message}]}, empty when nothing is wrong. */
    public List<Map<String, String>> list() {
        List<Map<String, String>> out = new ArrayList<>();
        if (auth != null && auth.oidcEnabled() && auth.oidc() != null && auth.oidc().provisioning()) {
            String role = defaultRole.get();
            if (role == null || role.isBlank()) role = auth.oidc().defaultRole();
            var r = role == null ? java.util.Optional.<org.kendar.llm.harness.identity.Role>empty() : permissions.role(role);
            if (r.isPresent()) {
                boolean none;
                try {
                    none = RoleLimits.of(r.get().settings()).none();
                } catch (IllegalArgumentException e) { // an unreadable entry limits nothing
                    none = true;
                }
                if (none) {
                    out.add(warning("autoprovision-no-limits", "Auto-provisioning is on and the default role '" + role
                            + "' has no limits: anyone who signs in can run without a cap. Set the role's limits "
                            + "(requestsPerMinute, runsPerHour, concurrentRuns, toolCallsPerDay, sandboxMinutesPerDay, "
                            + "uploadBytesPerDay, chats); see the trial role in docs/enterprise/open-test-recipes.md."));
                }
            }
        }
        return out;
    }

    /** Logs each warning once at WARN (startup). */
    public void logAtStartup() {
        for (Map<String, String> w : list()) log.warn("{}: {}", w.get("code"), w.get("message"));
    }

    private static Map<String, String> warning(String code, String message) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("code", code);
        m.put("message", message);
        return m;
    }
}
