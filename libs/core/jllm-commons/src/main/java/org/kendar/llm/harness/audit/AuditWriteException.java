package org.kendar.llm.harness.audit;

import org.kendar.llm.harness.error.HarnessException;

/**
 * An {@link AuditStore} could not write records ({@link AuditStore#append}); the store counted them in
 * {@link AuditStore#failures()}. Also thrown by host code that honours a denied audit hook, so the operation that raised
 * the event fails with it.
 */
public final class AuditWriteException extends HarnessException {

    public AuditWriteException(String message, Throwable cause) {
        super(message, cause);
    }

    public AuditWriteException(String message) {
        super(message);
    }
}
