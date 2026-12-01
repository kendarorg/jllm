package org.kendar.llm.harness.sandbox;

import java.util.Optional;

/**
 * Who looks after a sandbox container and when it was last used, one row per owner key ({@code chat/<id>} or
 * {@code user/<id>}). Several web nodes sharing one store may all serve a container; the lease only decides which node
 * may reap it, and the shared {@code lastUsed} keeps it alive while any node uses it.
 */
public interface SandboxLeaseStore {

    /** A row: the container, its docker host key, the node holding the lease, last use and lease end (epoch ms). */
    record Lease(String ownerKey, String container, String dockerHost, String nodeId, long lastUsed, long leaseUntil) {
    }

    /**
     * Atomically takes the lease when it is free, expired or already {@code nodeId}'s (creating the row, whose
     * {@code lastUsed} starts at {@code now}); true when the node holds it afterwards.
     */
    boolean tryAcquire(String key, String container, String dockerHost, String nodeId, long now, long leaseMillis);

    /** Extends the lease of {@code nodeId}; false when the row is gone or another node holds it. */
    boolean renew(String key, String nodeId, long now, long leaseMillis);

    /** Records a use of the container by any node. */
    void touch(String key, long lastUsed);

    /** Deletes the row (the container was removed or stopped). */
    void release(String key);

    Optional<Lease> get(String key);
}
