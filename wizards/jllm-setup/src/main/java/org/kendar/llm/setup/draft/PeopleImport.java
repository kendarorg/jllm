package org.kendar.llm.setup.draft;

import org.kendar.llm.harness.identity.Role;
import org.kendar.llm.harness.identity.RoleRepository;
import org.kendar.llm.harness.identity.User;
import org.kendar.llm.web.users.FileUserRepository;

import java.util.List;

/**
 * Writes imported roles and users into the draft's file store. Roles go first: a user needs its role to exist. The
 * administrator never expires, so an expiry in the source is dropped for the {@code admin} role.
 */
public final class PeopleImport {

    private PeopleImport() {
    }

    public static void roles(RoleRepository target, List<Role> roles) {
        roles.stream()
                .filter(role -> !role.fixed())
                .forEach(target::save);
    }

    public static void users(FileUserRepository target, List<User> users) {
        users.forEach(user -> copy(target, user));
    }

    private static void copy(FileUserRepository target, User user) {
        String id = user.id();
        if (user.externalId() != null) {
            target.createExternal(id, user.name(), user.role(), user.email(), user.externalId());
        } else {
            target.create(id, user.name(), user.role(), user.password(), user.email());
        }
        if (!user.credentials().isEmpty()) {
            target.setCredentials(id, user.credentials());
        }
        if (!user.disabledTools().isEmpty()) {
            target.setDisabledTools(id, user.disabledTools());
        }
        if (!user.disabledSkills().isEmpty()) {
            target.setDisabledSkills(id, user.disabledSkills());
        }
        if (user.settings() != null) {
            target.setSettings(id, user.settings());
        }
        target.setLimits(id, user.limits());
        target.setFlowTools(id, user.flowTools());
        if (!User.ADMIN_ROLE.equals(user.role())) {
            target.setExpiry(id, user.expiresAt());
        }
    }
}
