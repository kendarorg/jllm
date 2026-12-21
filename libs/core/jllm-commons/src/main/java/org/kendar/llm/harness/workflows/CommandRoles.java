package org.kendar.llm.harness.workflows;

import java.util.Set;

/**
 * Published by a multi-user host: which roles may run shell commands from a workflow (the {@code run-command} action,
 * checklist checks and commit). Administrators always may. Without this service the workflows plugin uses its
 * {@code commandRoles} setting (default: administrators only).
 */
@FunctionalInterface
public interface CommandRoles {

    /** Whether a user holding these roles may run shell commands. */
    boolean allowed(Set<String> roles);
}
