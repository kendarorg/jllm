package org.kendar.llm.evalrunner.docker;

/** Docker-side failure: the instance or task is reported as {@code setup_failed}. */
public final class ContainerError extends RuntimeException {
    public ContainerError(String message) {
        super(message);
    }
}
