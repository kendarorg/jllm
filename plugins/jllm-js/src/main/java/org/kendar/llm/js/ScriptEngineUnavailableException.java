package org.kendar.llm.js;

/** The selected strategy cannot run: the run fails closed with this message. */
public final class ScriptEngineUnavailableException extends org.kendar.llm.harness.error.HarnessException {

    public ScriptEngineUnavailableException(String message) {
        super(message);
    }

    public ScriptEngineUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
