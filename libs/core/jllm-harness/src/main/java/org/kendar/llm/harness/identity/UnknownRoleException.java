package org.kendar.llm.harness.identity;

import org.kendar.llm.harness.error.HarnessFailure;

/** A user was given a role that does not exist. */
public final class UnknownRoleException extends IllegalArgumentException implements HarnessFailure {

    public UnknownRoleException(String role) {
        super("Unknown role " + role);
    }
}
