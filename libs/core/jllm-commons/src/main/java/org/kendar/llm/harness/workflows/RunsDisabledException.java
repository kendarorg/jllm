package org.kendar.llm.harness.workflows;

import org.kendar.llm.harness.error.HarnessException;

/** A run was refused because an administrator switched runs off ({@link RunStartGate}); the web answers 503. */
public final class RunsDisabledException extends HarnessException {
    public RunsDisabledException(String message) {
        super(message);
    }
}
