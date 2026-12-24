package org.kendar.llm.web.commons.admin;

import org.kendar.llm.cluster.Cluster;
import org.kendar.llm.cluster.ClusterUnavailableException;
import org.kendar.llm.harness.settings.SettingsSink;
import org.kendar.llm.web.commons.ApiException;

import java.time.Duration;
import java.util.function.Supplier;

/**
 * Changes of the stored settings, one at a time over every node: a change holds a cluster lease and starts from a fresh
 * read of the store, so two administrators on two nodes never overwrite each other's change.
 */
public final class SettingsLease {

    private static final Duration WAIT = Duration.ofSeconds(10);

    private final Object lock = new Object();
    private final Cluster cluster;
    private final SettingsSink sink;

    public SettingsLease(Cluster cluster, SettingsSink sink) {
        this.cluster = cluster;
        this.sink = sink;
    }

    /**
     * Runs a change under the local lock and the cluster lease.
     *
     * @param lease the name of the lease
     * @param what  what is changed, for the messages: {@code The providers}
     */
    public <T> T write(String lease, String what, Supplier<T> change) {
        synchronized (lock) {
            try {
                long end = System.nanoTime() + WAIT.toNanos();
                while (!cluster.locks().acquire(lease, cluster.nodeId(), WAIT.multipliedBy(3))) {
                    if (System.nanoTime() > end) throw new ApiException(409, what + " are being changed on another node; try again");
                    lock.wait(100); // the lease is not held yet: other threads of this node may go on
                }
            } catch (ClusterUnavailableException e) {
                throw new ApiException(503, what + " cannot be changed now: the cluster backend is unavailable");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ApiException(503, "Interrupted");
            }
            try {
                sink.reload(); // another node's last change, applied here too
                return change.get();
            } finally {
                try {
                    cluster.locks().release(lease, cluster.nodeId());
                } catch (ClusterUnavailableException e) {
                    // the lease expires by itself
                }
            }
        }
    }
}
