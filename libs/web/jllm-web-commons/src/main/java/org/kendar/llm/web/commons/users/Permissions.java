package org.kendar.llm.web.commons.users;

import org.kendar.llm.harness.identity.User;
import org.kendar.llm.harness.identity.Role;
import org.kendar.llm.harness.identity.RoleSandbox;
import org.kendar.llm.harness.identity.UserRepository;
import org.kendar.llm.harness.identity.RoleRepository;
import org.kendar.llm.harness.identity.SkillRepository;
import org.kendar.llm.harness.settings.InstructionRepository;
import org.kendar.llm.harness.auth.UserPolicy;
import org.kendar.llm.harness.auth.UserPolicyResolver;
import org.kendar.llm.harness.auth.UserSkill;
import org.kendar.llm.harness.permission.ToolApprovalPolicy;
import org.kendar.llm.harness.tools.HarnessTool;
import org.kendar.llm.harness.util.Wildcard;

import java.nio.file.NoSuchFileException;
import java.util.*;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * The roles and what they let a user do. The roles an admin defines are kept by a {@link RoleRepository}; a role
 * without a valid record gets no tools. The {@code admin} role always has every tool; whether it is asked for approvals
 * is stored under its name (default: asked). A user narrows their role with {@code disabledTools}; their skills (global and own, minus
 * {@code disabledSkills}) travel in the policy.
 */
public final class Permissions {

    public static final Pattern ROLE = Pattern.compile("[a-z0-9_-]{1,64}");
    private static final UserPolicy NOTHING = UserPolicy.NONE;

    private final RoleRepository roles;
    private final List<java.util.function.Consumer<String>> cleanups = new java.util.concurrent.CopyOnWriteArrayList<>();
    private volatile InstructionRepository instructions = InstructionRepository.NONE;

    public Permissions(RoleRepository roles) {
        this.roles = roles;
    }

    /** The role and user instructions the policies carry (none unless given). */
    public InstructionRepository instructionRepository() {
        return instructions;
    }

    /** The role and user instructions the policies carry into the system prompt of the chats (default: none). */
    public Permissions instructions(InstructionRepository instructions) {
        this.instructions = instructions == null ? InstructionRepository.NONE : instructions;
        return this;
    }

    public static boolean validName(String role) {
        return role != null && ROLE.matcher(role).matches();
    }

    /** The role, or empty when it has no valid record. {@code admin} always exists. */
    public Optional<Role> role(String name) {
        if (User.ADMIN_ROLE.equals(name)) {
            return Optional.of(roles.find(name).map(r -> Role.admin(r.approval(), r.toolPermissions(), r.settings()))
                    .orElse(Role.ADMIN));
        }
        if (!validName(name)) return Optional.empty();
        return roles.find(name);
    }

    /** Every valid role, {@code admin} first. */
    public List<Role> roles() {
        List<Role> out = new ArrayList<>();
        out.add(role(User.ADMIN_ROLE).orElseThrow()); // the stored approval, permissions and settings
        roles.all().stream().filter(r -> validName(r.name()) && !r.fixed()).forEach(out::add);
        return out;
    }

    /** Stores a role (for {@code admin} its approval, permissions and settings; its tools are always all). @throws IllegalArgumentException for an invalid name */
    public Role save(Role role) {
        if (role.fixed()) { // tools are always all of them; the approval, permissions and settings are kept
            roles.save(Role.admin(role.approval(), role.toolPermissions(), role.settings()));
            return role(role.name()).orElseThrow();
        }
        if (!validName(role.name())) throw new IllegalArgumentException("Invalid role name: " + role.name());
        roles.save(role);
        return role(role.name()).orElseThrow();
    }

    /** Removes the role, after what is kept under its name elsewhere ({@link #onDelete}). */
    public boolean delete(String name) {
        if (User.ADMIN_ROLE.equals(name)) throw new IllegalArgumentException("The admin role cannot be deleted");
        if (!validName(name)) return false;
        cleanups.forEach(c -> c.accept(name));
        return roles.delete(name);
    }

    /** Run before a role is removed: a step that fails keeps the role, so that the removal can be tried again. */
    public void onDelete(java.util.function.Consumer<String> cleanup) {
        cleanups.add(cleanup);
    }

    /**
     * The sandbox of a user, that of their role. {@link RoleSandbox#NONE} for an unknown user or role: nothing opens a
     * shell by accident.
     */
    public RoleSandbox sandboxOf(UserRepository users, String userId) {
        if (userId == null || users == null) return RoleSandbox.NONE;
        return users.find(userId).flatMap(u -> role(u.role()).map(r -> r.sandbox().forUserChoice(scopeChoiceOf(u))))
                .orElse(RoleSandbox.NONE);
    }

    /** Key of the user's pick among the scopes their role allows, in the user's settings. */
    public static final String SCOPE_KEY = "sandboxScope";

    /** The scope the user picked ({@code chat} or {@code user}); null when none. Whether it is still allowed is the role's call. */
    public static String scopeChoiceOf(User u) {
        try {
            var v = new com.fasterxml.jackson.databind.ObjectMapper().readTree(u.settings()).path(SCOPE_KEY);
            return v.isTextual() && !v.asText().isBlank() ? v.asText() : null;
        } catch (java.io.IOException e) {
            return null;
        }
    }

    /** The settings JSON of a user with the scope pick set (or removed with null). */
    public static String withScopeChoice(String settingsJson, String scope) {
        try {
            var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            var n = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(
                    settingsJson == null || settingsJson.isBlank() ? "{}" : settingsJson);
            if (scope == null) n.remove(SCOPE_KEY); else n.put(SCOPE_KEY, scope);
            return mapper.writeValueAsString(n);
        } catch (java.io.IOException | ClassCastException e) {
            throw new IllegalArgumentException("The user settings are not an object", e);
        }
    }

    /** Whether one of the roles has {@code unattended: true}. */
    public boolean mayRunUnattended(Set<String> roleNames) {
        return roleNames != null && roleNames.stream().anyMatch(n -> role(n).map(Role::unattended).orElse(false));
    }

    /** Whether one of the roles has the {@code run-commands} setting on. */
    public boolean mayRunCommands(Set<String> roleNames) {
        return roleNames != null && roleNames.stream().anyMatch(n -> role(n).map(Role::mayRunCommands).orElse(false));
    }

    /** Whether any role has the shared-local sandbox. */
    public boolean usesSharedLocal() {
        return roles().stream().anyMatch(r -> r.sandbox().kind() == org.kendar.llm.harness.sandbox.SandboxKind.SHARED_LOCAL);
    }

    /** The policy of a role, or empty when the role has no valid record. */
    public Optional<UserPolicy> forRole(String role) {
        return role(role).map(Role::policy);
    }

    /**
     * Resolves the policy of the chat's user from their role, narrowed by their {@code disabledTools}. A chat without
     * a principal (ownerless, e.g. created outside the web API) gets no tools: on the web there is no single-user
     * default. Without a user repository (tests), the role alone decides.
     */
    public UserPolicyResolver resolver() {
        return resolver(null, null);
    }

    public UserPolicyResolver resolver(UserRepository users, SkillRepository skills) {
        return principal -> {
            if (principal == null) return NOTHING;
            Optional<User> user = users == null ? Optional.empty() : users.find(principal.id());
            String roleName = user.map(User::role)
                    .orElseGet(() -> principal.roles().stream().findFirst().orElse(null));
            if (users != null && user.isEmpty()) return NOTHING;
            Optional<Role> role = role(roleName);
            if (role.isEmpty()) return NOTHING;
            if (user.isEmpty()) return role.get().policy();
            return policyOf(role.get(), user.get(), skills, instructions);
        };
    }

    /** The role's policy narrowed by the user's settings, with the user's skills (global first, then own). */
    public static UserPolicy policyOf(Role role, User user, SkillRepository skills, InstructionRepository instructions) {
        List<String> disabledTools = user.disabledTools();
        Set<String> disabledSkills = new HashSet<>(user.disabledSkills());
        Predicate<HarnessTool> filter = t -> role.allows(t) && !Wildcard.matchesAny(disabledTools, t.name());
        ToolApprovalPolicy approvals = "off".equals(role.approval()) ? tool -> false : null;
        List<UserSkill> extra = new ArrayList<>();
        if (skills != null) {
            Set<String> taken = new HashSet<>();
            for (SkillRepository.Skill s : skills.global()) {
                taken.add(s.name());
                if (disabledSkills.contains(s.name())) continue;
                extra.add(new UserSkill(s.name(), s.description(), () -> skills.findGlobal(s.name())
                        .orElseThrow(() -> new NoSuchFileException("global skill " + s.name())).content()));
            }
            for (SkillRepository.Skill s : skills.own(user.id())) {
                if (taken.contains(s.name()) || disabledSkills.contains(s.name())) continue;
                extra.add(new UserSkill(s.name(), s.description(), () -> skills.findOwn(user.id(), s.name())
                        .orElseThrow(() -> new NoSuchFileException("own skill " + s.name())).content()));
            }
        }
        return new UserPolicy(filter, approvals, extra, name -> !disabledSkills.contains(name),
                role.toolPermissions().isEmpty() ? null : role::permissionOf,
                () -> instructions.renderFor(role.name(), user.id()),
                role.scopedInstructions() ? UserPolicy.Scoped.USER_CONTENT : UserPolicy.Scoped.OFF, role.allowedModes(),
                role.unattended(), role.alwaysAsk(), role.whitelist(), user.limits());
    }
}
