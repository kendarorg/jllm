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
}
