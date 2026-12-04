package org.kendar.llm.harness.spring;

import org.kendar.llm.harness.auth.HarnessPrincipal;

import java.util.function.Function;

/**
 * Turns a user id into a {@link HarnessPrincipal} (roles, attributes), for example from the application's user
 * database. A typed bean because a plain {@code Function<String, HarnessPrincipal>} bean would match every other
 * function of the context. Without one the principal is the id alone, with no roles.
 */
@FunctionalInterface
public interface HarnessPrincipalDirectory extends Function<String, HarnessPrincipal> {
}
