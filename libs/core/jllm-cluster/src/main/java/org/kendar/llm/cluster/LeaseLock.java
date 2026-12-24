package org.kendar.llm.cluster;

import java.time.Duration;
import java.util.Optional;

/**
 * Named leases with an owner and a time to live: the leader of a sweep, a lock held across nodes. A lease whose owner
 * stops renewing it expires, and another owner can take it. Times are the backend's. Every call may throw
 * {@link ClusterUnavailableException}.
 */
public interface LeaseLock {

    /**
     * Takes the lease for {@code owner}, or renews it when {@code owner} holds it already.
     *
     * @return whether {@code owner} holds the lease now
     */
    boolean acquire(String name, String owner, Duration ttl);

    /** Extends the lease when {@code owner} holds it. @return whether it was held and extended */
    boolean renew(String name, String owner, Duration ttl);

    /** Gives the lease up when {@code owner} holds it. @return whether it was held */
    boolean release(String name, String owner);

    /** The owner of a live lease. */
    Optional<String> owner(String name);
}
