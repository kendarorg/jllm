package org.kendar.llm.harness.identity;

import org.kendar.llm.harness.auth.FlowToolSwitches;
import org.kendar.llm.harness.auth.HarnessPrincipal;
import org.kendar.llm.harness.auth.UserLimits;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A user, as kept by a {@link UserRepository}.
 *
 * @param role           name of a role ({@link RoleRepository}); {@code admin} is the fixed administrator role
 * @param credentials    per call source ({@code mcp:<server>}, {@code api:<name>}) the headers to add; a value of the
 *                       form {@code env:NAME} is read from the environment at call time, anything else is ignored
 * @param password       stored password hash ({@code pbkdf2$...}, or {@code temp$pbkdf2$...} for a one-time password);
 *                       null = the default password (see {@code PasswordHasher#defaultPassword})
 * @param disabledTools  tool name patterns the user switched off for themselves (only narrows the role)
 * @param disabledSkills skill names the user switched off for themselves
 * @param externalId     {@code <issuer>#<sub>} of the identity provider account linked to the user; null = none
 * @param email          optional address, used to link a pre-created user to an identity provider account
 * @param settings       free-text JSON object of the user's own settings; {@code {}} when none. Validated when stored
 *                       ({@link UserRepository#setSettings}), so what is read back is always a JSON object
 * @param limits         the administrator's override of the run limits for this user ({@link UserLimits}); null fields
 *                       use the global value. Set through the user administration only ({@link UserRepository#setLimits}),
 *                       never by the user
 * @param flowTools      the tools the user switched off for their runs of each flow ({@link FlowToolSwitches}); only
 *                       narrows. Set by the user for themselves ({@link UserRepository#setFlowTools}); the limit the
 *                       administrator sets for a flow is in the flow itself
 * @param expiresAt      optional moment after which the user is removed with all their data by the expiry sweep
 *                       ({@link UserRepository#setExpiry}); null = never (the default)
 */
public record User(String id, String name, String role, Map<String, Map<String, String>> credentials,
                      String password, List<String> disabledTools, List<String> disabledSkills, String externalId, String email,
                   String settings, UserLimits limits, FlowToolSwitches flowTools, java.time.Instant expiresAt)
        implements Principal {

    public static final String ADMIN_ROLE = "admin";

    /**
     * Prefix of a stored hash that is a one-time password (set by an administrator): it signs in, and the user must
     * change it at once.
     */
    public static final String TEMPORARY_PREFIX = "temp$";

    public User {
        credentials = credentials == null ? Map.of() : credentials;
        disabledTools = disabledTools == null ? List.of() : List.copyOf(disabledTools);
        disabledSkills = disabledSkills == null ? List.of() : List.copyOf(disabledSkills);
        externalId = externalId == null || externalId.isBlank() ? null : externalId;
        email = email == null || email.isBlank() ? null : email.strip();
        settings = settings == null || settings.isBlank() ? "{}" : settings;
        limits = limits == null ? UserLimits.NONE : limits;
        flowTools = flowTools == null ? FlowToolSwitches.NONE : flowTools;
    }

    public User(String id, String name, String role, Map<String, Map<String, String>> credentials) {
        this(id, name, role, credentials, null, null, null, null, null, null, null, null, null);
    }

    /** Whether the user has an expiry and it is not after {@code now}; a user without expiry never expires. */
    public boolean expired(java.time.Instant now) {
        return expiresAt != null && !expiresAt.isAfter(now);
    }

    @Override
    public boolean admin() {
        return ADMIN_ROLE.equals(role);
    }

    @Override
    public Set<String> roles() {
        return role == null || role.isBlank() ? Set.of() : Set.of(role);
    }

    /** Whether the user is linked to an identity provider account. */
    public boolean external() {
        return externalId != null;
    }

    /** A linked user without a password hash signs in through the identity provider only. */
    public boolean passwordless() {
        return external() && (password == null || password.isBlank());
    }

    /** The default password applies only to users without an identity provider account. */
    public boolean usesDefaultPassword() {
        return !external() && (password == null || password.isBlank());
    }

    /** Whether the password is a one-time one ({@link #TEMPORARY_PREFIX}) that must be changed before anything else. */
    public boolean temporaryPassword() {
        return !external() && password != null && password.startsWith(TEMPORARY_PREFIX);
    }

    /** The user must set their own password before using the API: default or one-time password. */
    public boolean mustChangePassword() {
        return usesDefaultPassword() || temporaryPassword();
    }

    public HarnessPrincipal principal() {
        return new HarnessPrincipal(id, Set.of(role == null ? "none" : role), Map.of("name", name == null ? id : name));
    }
}
