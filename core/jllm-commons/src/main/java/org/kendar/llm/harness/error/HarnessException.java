package org.kendar.llm.harness.error;

/** Base of jllm's unchecked exceptions. Extend this, never RuntimeException. */
public abstract class HarnessException extends RuntimeException implements HarnessFailure {
    protected HarnessException(String message) {
        super(message);
    }

    protected HarnessException(String message, Throwable cause) {
        super(message, cause);
    }

    /** For control-flow signals: no suppression, no stack trace. */
    protected HarnessException(String message, Throwable cause, boolean suppression, boolean stackTrace) {
        super(message, cause, suppression, stackTrace);
    }
}
