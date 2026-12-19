package org.kendar.llm.harness.error;

/**
 * A tool call refused because of its input or the state it targets (bad argument, missing file, text not found):
 * deliberate, and the model needs the message to correct the call. Still an {@link IllegalArgumentException}.
 */
public class ToolInputException extends IllegalArgumentException implements HarnessFailure {
    public ToolInputException(String message) {
        super(message);
    }

    public ToolInputException(String message, Throwable cause) {
        super(message, cause);
    }
}
