package org.kendar.llm.harness.llm;

/**
 * Whether the model call running on this thread carries the caller's own provider key (a user key of
 * {@code userAuth}), set by the provider authentication and read by {@link PricingModelClient}: a call paid with the
 * user's own key is not charged to the user's budget. The flag lives for one call on the calling thread.
 */
final class OwnKeyCall {
    private static final ThreadLocal<Boolean> OWN = new ThreadLocal<>();

    private OwnKeyCall() {
    }

    /** Starts a call: nothing is known about its key yet. */
    static void clear() {
        OWN.remove();
    }

    /** The credential kind reported by the authentication: {@code user} (their own) or {@code shared}. */
    static void credential(String kind) {
        if ("user".equals(kind)) OWN.set(Boolean.TRUE);
    }

    static boolean own() {
        return Boolean.TRUE.equals(OWN.get());
    }
}
