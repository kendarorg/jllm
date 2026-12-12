package org.kendar.llm.cluster;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.HexFormat;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The liveness lease of this node: {@code node:<id>} in the {@link LeaseLock}, renewed every
 * {@link #RENEW_EVERY} while the process lives and expiring {@link #TTL} after it dies. Other nodes read it with
 * {@link Cluster#alive}: the sandbox takes over the containers of a node whose lease expired.
 * <p>
 * The owner of the lease is the node id plus a token of this start, so a second process started with the id of a
 * live node is told apart and refused ({@link #start}): two live processes with one id would each think the other's
 * containers are their own.
 */
public final class NodeLiveness implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(NodeLiveness.class);
    /** How long the lease outlives the last renewal. */
    public static final Duration TTL = Duration.ofSeconds(5);
    static final Duration RENEW_EVERY = Duration.ofMillis(1500);

    private final Cluster cluster;
    private final String name;
    private final String owner;
    private final Duration ttl;
    private volatile ScheduledExecutorService timer;

    public NodeLiveness(Cluster cluster) {
        this(cluster, TTL);
    }

    NodeLiveness(Cluster cluster, Duration ttl) {
        this.cluster = cluster;
        this.ttl = ttl;
        this.name = Cluster.livenessLease(cluster.nodeId());
        byte[] b = new byte[6];
        new SecureRandom().nextBytes(b);
        this.owner = cluster.nodeId() + "#" + HexFormat.of().formatHex(b);
    }

    /**
     * Takes the lease and starts renewing it. A lease of the same id left by a previous start (a restart within the
     * TTL) is waited for; one that is still renewed after that belongs to a live process.
     *
     * @throws IllegalStateException when another live process holds the id
     */
    public NodeLiveness start() {
        long end = System.nanoTime() + ttl.plusSeconds(1).toNanos();
        while (true) {
            try {
                if (cluster.locks().acquire(name, owner, ttl)) break;
            } catch (ClusterUnavailableException e) { // boundary: the renewals retry; the start goes on
                log.warn("Liveness lease of node {} not taken yet: {}", cluster.nodeId(), e.getMessage());
                break;
            }
            if (System.nanoTime() > end) {
                throw new IllegalStateException("Another live node uses the node id '" + cluster.nodeId()
                        + "' (held by " + cluster.locks().owner(name).orElse("?") + "): give each node its own "
                        + "jllm.cluster.node-id");
            }
            try {
                Thread.sleep(250);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while taking the liveness lease", e);
            }
        }
        ScheduledExecutorService t = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread th = new Thread(r, "jllm-node-liveness");
            th.setDaemon(true);
            return th;
        });
        long every = Math.max(50, Math.min(RENEW_EVERY.toMillis(), ttl.toMillis() / 3));
        t.scheduleWithFixedDelay(this::renew, every, every, TimeUnit.MILLISECONDS);
        timer = t;
        return this;
    }

    /** The owner value of this start (node id and token). */
    public String owner() {
        return owner;
    }

    void renew() {
        try {
            if (!cluster.locks().acquire(name, owner, ttl)) {
                log.error("The liveness lease of node {} is held by {}: another process uses this node id",
                        cluster.nodeId(), cluster.locks().owner(name).orElse("?"));
            }
        } catch (RuntimeException e) { // boundary: the next renewal retries
            log.warn("Liveness lease of node {} not renewed: {}", cluster.nodeId(), e.getMessage());
        }
    }

    /** Stops the renewals without giving the lease up: what a crash looks like to the other nodes (tests). */
    void stopRenewing() {
        ScheduledExecutorService t = timer;
        if (t != null) t.shutdownNow();
    }

    @Override
    public void close() {
        stopRenewing();
        try {
            cluster.locks().release(name, owner);
        } catch (RuntimeException e) { // boundary: the lease expires by itself
            log.debug("Liveness lease of node {} not released: {}", cluster.nodeId(), e.getMessage());
        }
    }
}
