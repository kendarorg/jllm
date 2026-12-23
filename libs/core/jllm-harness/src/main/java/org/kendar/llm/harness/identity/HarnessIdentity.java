package org.kendar.llm.harness.identity;

import org.kendar.llm.harness.auth.CredentialResolver;
import org.kendar.llm.harness.auth.HarnessPrincipal;
import org.kendar.llm.harness.auth.UserPolicy;
import org.kendar.llm.harness.auth.UserPolicyResolver;

import java.util.function.Function;

/** What the harness needs to know about users: their credentials, tool policy, and principal by id. */
public interface HarnessIdentity {

    /** No credentials, no tools, no principals. */
    HarnessIdentity NONE = new HarnessIdentity() {
        @Override
        public CredentialResolver credentials() {
            return CredentialResolver.NONE;
        }

        @Override
        public UserPolicyResolver policies() {
            return UserPolicyResolver.single(UserPolicy.NONE);
        }

        @Override
        public Function<String, HarnessPrincipal> principals() {
            return id -> null;
        }
    };

    CredentialResolver credentials();

    UserPolicyResolver policies();

    /** The sandbox of a user id (that of their role); {@link RoleSandbox#NONE} when unknown. */
    default Function<String, RoleSandbox> sandboxes() {
        return id -> RoleSandbox.NONE;
    }

    /**
     * The docker host of a user id: their own override, else the main one the admin named; null: the process's
     * DOCKER_HOST.
     */
    default Function<String, org.kendar.llm.harness.sandbox.DockerHostSpec> dockerHosts() {
        return id -> null;
    }

    /** Every docker host of the admin allowlist (the orphan sweep visits each); empty: only the main host. */
    default java.util.List<org.kendar.llm.harness.sandbox.DockerHostSpec> allDockerHosts() {
        return java.util.List.of();
    }

    /**
     * The docker hosts a user without an override is placed on, the least loaded first (the admin chose
     * {@code placement: least-loaded}); empty: such a user gets the main host of {@link #dockerHosts()}.
     */
    default java.util.List<org.kendar.llm.harness.sandbox.DockerHostSpec> placementPool() {
        return java.util.List.of();
    }

    /** The endpoints of the allowlist hosts the admin marked lost (their owners were moved; the sweep empties them). */
    default java.util.Set<String> lostDockerHosts() {
        return java.util.Set.of();
    }

    /**
     * This deployment's id: mixed into sandbox container/volume names and carried as a label, so two installations
     * sharing one Docker host never collide on a chat or user id the other happens to reuse, and the orphan sweep
     * never removes the other's containers; null: not configured (a single installation on the host).
     */
    default String installationId() {
        return null;
    }

    /**
     * The image reference of a role's sandbox, taken from the admin's allowed-image list: the role's default,
     * pinned by digest when the entry has one. Null: the role names none, the configured default image applies.
     *
     * @throws IllegalStateException when the role names an image that is not (or no longer) on the allowed list
     */
    default Function<RoleSandbox, String> sandboxImages() {
        return rs -> null;
    }

    /** Whether a user holding these roles may own an unattended flow (a role with {@code unattended: true}). */
    default boolean mayRunUnattended(java.util.Set<String> roles) {
        return false;
    }

    /** Whether a user holding these roles may run shell commands from workflows (a role with {@code run-commands: true}). */
    default boolean mayRunCommands(java.util.Set<String> roles) {
        return false;
    }

    /**
     * Where the tools a user switched off per flow are kept (their profile); none by default, then the workflows plugin
     * keeps them in a file of its own.
     */
    default org.kendar.llm.harness.workflows.FlowToolSwitchService flowToolSwitches() {
        return null;
    }

    /** Whether any role has the {@code shared-local} sandbox: the host then refuses to start without a working one. */
    default boolean usesSharedLocal() {
        return false;
    }

    /** The cost budget of the users, checked before every model turn; none by default. */
    default org.kendar.llm.harness.auth.BudgetGuard budget() {
        return org.kendar.llm.harness.auth.BudgetGuard.NONE;
    }

    /** The principal of a user id; null when unknown. */
    Function<String, HarnessPrincipal> principals();

    /**
     * Directory of the users' OAuth token files when the settings name none ({@code tokenStore.dir}); null = the
     * harness default.
     */
    default java.nio.file.Path tokenDir() {
        return null;
    }

    /**
     * Where the users' OAuth tokens are kept (e.g. a database); null = the store the {@code tokenStore} settings
     * describe, with {@link #tokenDir()} as default directory.
     */
    default org.kendar.llm.harness.auth.TokenStore tokenStore() {
        return null;
    }
}
