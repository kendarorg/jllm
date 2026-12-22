package org.kendar.llm.cluster;

import org.kendar.llm.cluster.memory.MemoryClusterEvents;
import org.kendar.llm.cluster.memory.MemoryClusterSignals;
import org.kendar.llm.cluster.memory.MemoryExpiringStore;
import org.kendar.llm.cluster.memory.MemoryLeaseLock;
import org.kendar.llm.cluster.memory.MemorySharedCounters;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * The cluster coordination of one node: its id and the five ports. {@link #memory} is the single-node default (every
 * port in this process, nothing shared); a shared backend ({@code jllm-cluster-redis}) builds one with
 * {@link #Cluster(String, String, ExpiringStore, SharedCounters, LeaseLock, ClusterEvents, ClusterSignals, Runnable, LongSupplier, AutoCloseable)}.
 * <p>
 * Also the two helpers every caller needs: {@link #runAsLeader} (one node runs a periodic job) and {@link #failOpen}
 * (a check let through because the backend is down, counted and logged).
 */
public final class Cluster implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(Cluster.class);
    private static final SecureRandom RANDOM = new SecureRandom();
    /** The name of the in-memory backend. */
    public static final String MEMORY = "memory";
    private static final long LOG_EVERY_MILLIS = 60_000;

    private final String nodeId;
    private final String backend;
    private final ExpiringStore expiring;
    private final SharedCounters counters;
    private final LeaseLock locks;
    private final ClusterEvents events;
    private final ClusterSignals signals;
    private final Runnable ping;
    private final LongSupplier errors;
    private final AutoCloseable onClose;
    private final AtomicLong failOpen = new AtomicLong();
    /** The liveness of this process on a shared cluster; null: none built (tests, tools): not gated. */
    private volatile NodeLiveness liveness;
    private final Map<String, Long> lastLogged = new ConcurrentHashMap<>();

    /**
     * @param nodeId  this node, unique in the cluster
     * @param backend the backend name ({@value #MEMORY}, {@code redis})
     * @param ping    throws {@link ClusterUnavailableException} when the backend does not answer (readiness)
     * @param errors  how many calls did not reach the backend since the start (metrics); null: none counted
     * @param onClose closes the backend's connections; may be null
     */
    public Cluster(String nodeId, String backend, ExpiringStore expiring, SharedCounters counters, LeaseLock locks,
                   ClusterEvents events, ClusterSignals signals, Runnable ping, LongSupplier errors, AutoCloseable onClose) {
        if (nodeId == null || nodeId.isBlank()) throw new IllegalArgumentException("The node id of the cluster is empty");
        this.nodeId = nodeId;
        this.backend = Objects.requireNonNull(backend);
        this.expiring = Objects.requireNonNull(expiring);
        this.counters = Objects.requireNonNull(counters);
        this.locks = Objects.requireNonNull(locks);
        this.events = Objects.requireNonNull(events);
        this.signals = Objects.requireNonNull(signals);
        this.ping = ping == null ? () -> { } : ping;
        this.errors = errors == null ? () -> 0L : errors;
        this.onClose = onClose;
    }

    /** The single-node cluster: every port in memory, on the system clock, under a random node id. */
    public static Cluster memory() {
        return memory(defaultNodeId(), Clock.systemUTC());
    }

    /** The single-node cluster on {@code clock} (tests move it). */
    public static Cluster memory(String nodeId, Clock clock) {
        return new Cluster(nodeId, MEMORY, new MemoryExpiringStore(clock), new MemorySharedCounters(clock),
                new MemoryLeaseLock(clock), new MemoryClusterEvents(clock), new MemoryClusterSignals(nodeId), null, null, null);
    }

    /**
     * The host name: stable across restarts, so a restarted node finds its own leases (sandbox containers) again. Two
     * processes on one host need {@code jllm.cluster.node-id}; {@link NodeLiveness} refuses a second live node with
     * the same id.
     */
    public static String defaultNodeId() {
        String host;
        try {
            host = java.net.InetAddress.getLocalHost().getHostName();
        } catch (java.io.IOException e) {
            host = null;
        }
        if (host == null || host.isBlank()) {
            throw new IllegalStateException("The host name is unknown: set jllm.cluster.node-id to a stable, unique id");
        }
        return host.replaceAll("[^A-Za-z0-9_.-]", "-");
    }

    /** A random id (tests, and the single-use clusters of tools that do not keep leases). */
    public static String randomNodeId() {
        byte[] b = new byte[6];
        RANDOM.nextBytes(b);
        return "node-" + HexFormat.of().formatHex(b);
    }

    /** Name of the liveness lease of a node (see {@link NodeLiveness}). */
    static String livenessLease(String nodeId) {
        return "node:" + nodeId;
    }

    /**
     * Whether the node holds its liveness lease ({@link NodeLiveness}): false once a dead node's lease expired, about
     * {@link NodeLiveness#TTL} after it stopped renewing. Only meaningful on a {@link #shared} cluster.
     *
     * @throws ClusterUnavailableException when the backend does not answer (callers treat it as alive)
     */
    public boolean alive(String node) {
        return locks.owner(livenessLease(node)).isPresent();
    }

    public String nodeId() {
        return nodeId;
    }

    /** Gates this cluster on {@code l} (see {@link #live}); the last one built wins. */
    void attach(NodeLiveness l) {
        this.liveness = l;
    }

    /**
     * Whether this process may take work that other nodes could take over (run leases, sandbox containers, leader
     * jobs): on a shared cluster, while its {@link NodeLiveness} is {@link NodeLiveness#live live}. Always true on a
     * {@value #MEMORY} cluster and on a shared one without a {@link NodeLiveness}.
     */
    public boolean live() {
        NodeLiveness l = liveness;
        return !shared() || l == null || l.live();
    }

    public String backend() {
        return backend;
    }

    /** Whether the state is shared with other nodes (false for {@value #MEMORY}). */
    public boolean shared() {
        return !MEMORY.equals(backend);
    }

    public ExpiringStore expiring() {
        return expiring;
    }

    public SharedCounters counters() {
        return counters;
    }

    public LeaseLock locks() {
        return locks;
    }

    public ClusterEvents events() {
        return events;
    }

    public ClusterSignals signals() {
        return signals;
    }

    /** @throws ClusterUnavailableException when the backend does not answer */
    public void ping() {
        ping.run();
    }

    /**
     * Runs {@code task} when this node takes the lease of {@code job}, and keeps the lease for {@code hold} even after the
     * task ends, so the other nodes skip the same period. A dead leader's lease expires after {@code hold}. When the
     * backend is down, or this node is not {@link #live}, the cycle is skipped. Never throws for the lease; the task's
     * own exceptions propagate.
     *
     * @return whether the task ran here
     */
    public boolean runAsLeader(String job, Duration hold, Runnable task) {
        if (!live()) {
            logLimited("leader:" + job, "Job {} skipped: this node is not live in the cluster", job);
            return false;
        }
        boolean leader;
        try {
            leader = locks.acquire("leader:" + job, nodeId, hold);
        } catch (ClusterUnavailableException e) {
            logLimited("leader:" + job, "Job {} skipped: the cluster backend is unavailable ({})", job, e.getMessage());
            return false;
        }
        if (!leader) {
            log.debug("Job {} runs on another node this period", job);
            return false;
        }
        task.run();
        return true;
    }

    /**
     * A check let through because the backend is down (rate limits fail open): counted, logged at most once a minute
     * per {@code what}.
     */
    public void failOpen(String what, RuntimeException cause) {
        failOpen.incrementAndGet();
        logLimited("open:" + what, "{} let through: the cluster backend is unavailable ({})", what,
                cause == null ? "" : cause.getMessage());
    }

    /** How many checks were let through since the start because the backend was down. */
    public long failOpenCount() {
        return failOpen.get();
    }

    /** How many calls of this node did not reach the backend since the start (0 for {@value #MEMORY}). */
    public long errorCount() {
        return errors.getAsLong();
    }

    private void logLimited(String key, String format, Object... args) {
        long now = System.currentTimeMillis();
        Long last = lastLogged.get(key);
        if (last != null && now - last < LOG_EVERY_MILLIS) return;
        if (lastLogged.size() > 1000) lastLogged.clear();
        lastLogged.put(key, now);
        log.warn(format, args);
    }

    @Override
    public void close() {
        if (onClose == null) return;
        try {
            onClose.close();
        } catch (Exception e) { // boundary: shutdown goes on
            log.warn("Cluster backend {} not closed cleanly: {}", backend, e.toString());
        }
    }
}
