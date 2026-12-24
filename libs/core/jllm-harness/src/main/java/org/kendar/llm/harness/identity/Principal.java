package org.kendar.llm.harness.identity;

import java.util.Set;

/** The signed-in user of a web request, as the common API sees it. Supplied by the authentication implementation. */
public interface Principal {

    /** Request attribute holding the {@link Principal} of an authenticated {@code /api/**} call. */
    String ATTR = "jllm.user";

    String id();

    /** Sees every chat and may run the global slash commands. */
    boolean admin();

    /** The roles the user holds, as plugins see them; by default {@code admin} for an administrator, else none. */
    default Set<String> roles() {
        return admin() ? Set.of("admin") : Set.of();
    }
}
