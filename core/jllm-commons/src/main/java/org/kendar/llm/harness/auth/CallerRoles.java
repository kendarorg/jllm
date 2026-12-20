package org.kendar.llm.harness.auth;

import org.kendar.llm.harness.tools.ToolContext;

import java.util.Set;

/**
 * Published by the harness in the service registry: the roles of the user behind a tool call, resolved per call from the
 * chat's principal. Empty for a host without users (the command line) and for a chat without principal.
 */
@FunctionalInterface
public interface CallerRoles {

    Set<String> rolesOf(ToolContext ctx);
}
