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
 * {@link Cluster#alive}: they take over the runs and the sandbox containers of a node whose lease expired.
 * <p>
 * The owner of the lease is the node id plus a token of this start, so a second process started with the id of a
 * live node is told apart: two live processes with one id would each think the other's runs and containers are their
 * own. This process is <em>live</em> ({@link #live}) once it took the lease, until it is closed or another process
 * holds the lease. Built on a cluster, it gates that cluster ({@link Cluster#live}).
 * <ul>
 *   <li>Not live at the start until the lease is taken: a backend that does not answer leaves the node running but not
 *       live, and the renewals keep trying.</li>
 *   <li>Still live when renewals fail because the backend does not answer: the next renewal takes the lease again.</li>
 *   <li>Lost for good ({@link #lost}) when another process holds the lease: once this process held it, at once; before
 *       that, after the time a previous process of this node may still hold it ({@link #TTL} plus a second).</li>
 * </ul>
 */
public final class NodeLiveness implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(NodeLiveness.class);
    /** How long the lease outlives the last renewal. */
    public static final Duration TTL = Duration.ofSeconds(5);
    static final Duration RENEW_EVERY = Duration.ofMillis(1500);
    private static final long LOG_EVERY_NANOS = TimeUnit.MINUTES.toNanos(1);

    private final Cluster cluster;
    private final String name;
    private final String owner;
    private final Duration ttl;
    private final long graceNanos;
    private volatile ScheduledExecutorService timer;

    // guarded by this
    private boolean held;
    private boolean lost;
    private boolean closed;
    private String holder;
    private long refusedSince;
    private boolean refused;
    private long lastWarned;
    private boolean warned;

    public NodeLiveness(Cluster cluster) {
        this(cluster, TTL);
    }

    NodeLiveness(Cluster cluster, Duration ttl) {
        this.cluster = cluster;
        this.ttl = ttl;
        this.graceNanos = ttl.plusSeconds(1).toNanos();
        this.name = Cluster.livenessLease(cluster.nodeId());
        byte[] b = new byte[6];
        new SecureRandom().nextBytes(b);
        this.owner = cluster.nodeId() + "#" + HexFormat.of().formatHex(b);
        cluster.attach(this);
    }

    /**
     * Takes the lease and starts renewing it. A lease of the same id left by a previous start (a restart within the
     * TTL) is waited for; one that is still renewed after that belongs to a live process. A backend that does not
     * answer does not stop the start: the node is not live until a renewal takes the lease.
     *
     * @throws IllegalStateException when another live process holds the id
     */
    public NodeLiveness start() {
        long end = System.nanoTime() + graceNanos;
        while (true) {
            try {
                if (take()) break;
            } catch (ClusterUnavailableException e) { // boundary: not live; the renewals keep trying
                log.warn("Liveness lease of node {} not taken: the node is not live until it is ({})",
                        cluster.nodeId(), e.getMessage());
                break;
            }
            if (System.nanoTime() - end > 0) {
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

    /**
     * Whether this process took the lease since its start, and neither was closed nor {@link #lost} it. Renewals that
     * fail because the backend does not answer leave it live.
     */
    public synchronized boolean live() {
        return held && !lost && !closed;
    }

    /** Whether another process holds the lease of this node id: this process stays not live. */
    public synchronized boolean lost() {
        return lost;
    }

    /** The owner of the lease when {@link #lost}, else null. */
    public synchronized String holder() {
        return holder;
    }

    /** One acquisition. @return false when another owner holds the lease */
    private boolean take() {
        if (!cluster.locks().acquire(name, owner, ttl)) return false;
        synchronized (this) {
            if (!closed) held = true;
            refused = false;
        }
        return true;
    }

    void renew() {
        try {
            if (take()) return;
            String other = cluster.locks().owner(name).orElse("?");
            boolean lose;
            synchronized (this) {
                long now = System.nanoTime();
                if (!refused) {
                    refused = true;
                    refusedSince = now;
                }
                // a previous process of this node may still hold it for a TTL: wait for that only before holding it
                lose = !lost && (held || now - refusedSince > graceNanos);
                if (lose) {
                    lost = true;
                    holder = other;
                }
            }
            if (lose) {
                log.error("The liveness lease of node {} is held by {}: another process uses this node id. This "
                        + "process stays not live and takes no more work", cluster.nodeId(), other);
                stopRenewing();
            }
        } catch (RuntimeException e) { // boundary: the next renewal retries
            boolean report;
            synchronized (this) {
                long now = System.nanoTime();
                report = !warned || now - lastWarned > LOG_EVERY_NANOS;
                if (report) {
                    warned = true;
                    lastWarned = now;
                }
            }
            if (report) log.warn("Liveness lease of node {} not renewed: {}", cluster.nodeId(), e.getMessage());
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
        synchronized (this) {
            closed = true;
        }
        try {
            cluster.locks().release(name, owner);
        } catch (RuntimeException e) { // boundary: the lease expires by itself
            log.debug("Liveness lease of node {} not released: {}", cluster.nodeId(), e.getMessage());
        }
    }
}
