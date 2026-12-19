package org.kendar.llm.cluster;

import org.kendar.llm.harness.error.HarnessException;

/**
 * The cluster backend cannot be reached or did not answer in time. Callers choose per use: sign-in locks and approvals
 * fail closed, rate limits fail open (counted by {@link Cluster#failOpen}), sweeps skip the cycle, handshakes fail the
 * login with a clear error.
 */
public final class ClusterUnavailableException extends HarnessException {

    public ClusterUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
