package org.kendar.llm.harness.sandbox;

import java.util.List;
import java.util.Optional;

/**
 * Who looks after a sandbox container and when it was last used, one row per owner key ({@code chat/<id>} or
 * {@code user/<id>}). Several web nodes sharing one store may all serve a container; the lease decides which node may
 * create, recreate, stop or reap it, and the shared {@code lastUsed} keeps it alive while any node uses it.
 * <p>
 * Every time of a row and every expiry decision is taken from the store's own clock ({@link #now}; the database time
 * for the SQL store), never from the clock of the calling node, so a node whose clock is off neither steals a live
 * lease nor keeps a dead one alive.
 */
public interface SandboxLeaseStore {

    /** A row: the container, its docker host key, the node holding the lease, last use and lease end (store epoch ms). */
    record Lease(String ownerKey, String container, String dockerHost, String nodeId, long lastUsed, long leaseUntil) {

        /** Whether the lease still runs at {@code now} (store time). */
        public boolean live(long now) {
            return leaseUntil >= now;
        }
    }

    /** The store's clock (epoch ms), the one every row is written with. */
    long now();

    /**
     * Atomically takes the lease when it is free, expired or already {@code nodeId}'s (creating the row, whose
     * {@code lastUsed} starts at the store's now); true when the node holds it afterwards.
     */
    boolean tryAcquire(String key, String container, String dockerHost, String nodeId, long leaseMillis);

    /** Extends the lease of {@code nodeId}; false when the row is gone or another node holds it. */
    boolean renew(String key, String nodeId, long leaseMillis);

    /**
     * Takes a lease that is still running from {@code deadNode}, whose node is known to be dead (its liveness lease
     * expired). Atomic: only when {@code deadNode} still holds the row; true when {@code nodeId} holds it afterwards.
     */
    boolean takeOver(String key, String deadNode, String nodeId, long leaseMillis);

    /** Records a use of the container by any node, at the store's now. */
    void touch(String key);

    /** Deletes the row (the container was removed or stopped). */
    void release(String key);

    Optional<Lease> get(String key);

    /** Every row (the placement counts them per docker host; the dead-holder sweep walks them). */
    List<Lease> all();
}
