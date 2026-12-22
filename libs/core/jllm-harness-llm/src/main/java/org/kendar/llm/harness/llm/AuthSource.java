package org.kendar.llm.harness.llm;

import org.kendar.llm.harness.auth.AuthProvider;
import org.kendar.llm.harness.auth.HarnessPrincipal;

/**
 * The credentials of a model client, resolved for the user of each call. A client binds it once at the entry of
 * {@code complete}, {@code stream} and {@code simpleComplete} with the caller of that call and keeps the result for the
 * header lookup, the 401 refresh and the retries, so a retry never switches to another user's credential.
 */
@FunctionalInterface
public interface AuthSource {

    /**
     * @param caller the user the call is made for; null when there is none (the global credential only)
     * @return the headers of this call; {@link AuthProvider#headers()} throws
     *         {@link org.kendar.llm.harness.auth.LoginRequiredException} when the caller has no usable credential
     */
    AuthProvider bind(HarnessPrincipal caller);

    /** Whether a call made for {@code caller} would find a credential (no network, no refresh). */
    default boolean canAuthenticate(HarnessPrincipal caller) {
        return true;
    }
}
