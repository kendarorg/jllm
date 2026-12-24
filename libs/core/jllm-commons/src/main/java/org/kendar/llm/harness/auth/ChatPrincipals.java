package org.kendar.llm.harness.auth;

/** Published by the harness in the service registry: the user a chat belongs to, resolved at each call. */
@FunctionalInterface
public interface ChatPrincipals {

    /** @return null for a host without users (the command line), a null chat and a chat without principal */
    HarnessPrincipal principalOf(String chatId);
}
