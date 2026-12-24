package org.kendar.llm.harness.error;

/**
 * Marker for every failure jllm raises on purpose. Implemented by {@link HarnessException} and by
 * the few exceptions that must keep a JDK superclass (IOException, IllegalArgumentException, ...).
 */
public interface HarnessFailure {
    /** The throwable itself; lets callers treat the marker as a Throwable without a cast. */
    default Throwable asThrowable() {
        return (Throwable) this;
    }

    /**
     * The text a boundary may show to a client or a model: the message of a deliberate failure, and only the
     * type of anything else (its message can carry paths, SQL or other internals; the boundary logs it instead).
     */
    static String publicMessage(Throwable t) {
        if (t instanceof HarnessFailure) return String.valueOf(t.getMessage());
        return "Unexpected " + t.getClass().getSimpleName();
    }
}
