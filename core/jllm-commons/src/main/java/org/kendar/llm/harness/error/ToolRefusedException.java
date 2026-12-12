package org.kendar.llm.harness.error;

/**
 * A tool call refused or failed on purpose (blocked address, failed download, redirect policy): deliberate, and
 * the model needs the message. Still an {@link IllegalStateException}.
 */
public class ToolRefusedException extends IllegalStateException implements HarnessFailure {
    public ToolRefusedException(String message) {
        super(message);
    }

    public ToolRefusedException(String message, Throwable cause) {
        super(message, cause);
    }
}
