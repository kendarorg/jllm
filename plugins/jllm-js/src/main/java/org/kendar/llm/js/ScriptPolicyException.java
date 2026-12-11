package org.kendar.llm.js;

/** A call a {@link ScriptPolicy} did not let through, or a tool that failed; the message is the script's {@code Error}. */
public final class ScriptPolicyException extends org.kendar.llm.harness.error.HarnessException {

    private final CallDecision decision;

    public ScriptPolicyException(CallDecision decision, String message) {
        super(message);
        this.decision = decision;
    }

    public CallDecision decision() {
        return decision;
    }
}
