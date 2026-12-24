package org.kendar.llm.harness.sandbox;

import com.fasterxml.jackson.databind.JsonNode;
import org.kendar.llm.harness.HarnessConfig;
import org.kendar.llm.harness.sandbox.RemoteExecSandboxExecutor.Kind;
import org.kendar.llm.harness.sandbox.WorkspaceBackups.Backup;
import org.kendar.llm.harness.tools.ExternalLinks;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.kendar.llm.cluster.Cluster;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Lifecycle of the sandbox containers of one front end: get-or-start by scope key, creation with the resource limits
 * of the {@link Placement}, reuse, removal, the periodic sweep that applies the clean-up policy to idle containers, and
 * the sweeps of orphans and dropped users. The executor above it only deals with the chat's work dir.
 */
final class ContainerRegistry {

    private static final Logger log = LoggerFactory.getLogger(ContainerRegistry.class);
    private static final String AGENT_RESOURCE = "sandbox-agent.py";
    private static final Duration START_TIMEOUT = Duration.ofSeconds(60);
    private static final Duration TRANSFER_TIMEOUT = Duration.ofMinutes(10);
    static final long SWEEP_PERIOD_SECONDS = 60;

    /** A started container and the way to talk to its daemon. */
    static final class Container {
        final String name;
        volatile DaemonClient client;
        final DockerEndpoint endpoint;
        final ExecTunnel tunnel;
        final Placement placement;
        private final java.time.Clock clock;
        /** Last use on this node, on this node's clock. */
        volatile long lastUsed;
        /** Last heartbeat on the shared lease store. */
        volatile long beat;
        /** End of the pinned certificate; null when there is none. */
        volatile java.time.Instant certExpiry;
        /** Last expiry-warning check of an operator certificate (epoch millis), and whether it was warned about. */
        volatile long certChecked;
        volatile boolean certWarned;
        private final java.util.concurrent.atomic.AtomicInteger running = new java.util.concurrent.atomic.AtomicInteger();

        /** A command starts: the sweep leaves the container alone until {@link #end}. */
        void begin() {
            running.incrementAndGet();
            lastUsed = clock.millis();
        }

        /** The command ended: the idle period starts now. */
        void end() {
            lastUsed = clock.millis();
            running.decrementAndGet();
        }

        /** Whether a command is running in it. */
        boolean busy() {
            return running.get() > 0;
        }

        Container(String name, DaemonClient client, DockerEndpoint endpoint, ExecTunnel tunnel, Placement placement,
                  java.time.Clock clock) {
            this.name = name;
            this.client = client;
            this.endpoint = endpoint;
            this.tunnel = tunnel;
            this.placement = placement;
            this.clock = clock;
            this.lastUsed = clock.millis();
        }

        void close() {
            if (tunnel != null) tunnel.close();
        }

        /** The pinned certificate lapses within {@code margin}. */
        boolean certExpiresWithin(Duration margin) {
            java.time.Instant e = certExpiry;
            return e != null && !e.isAfter(java.time.Instant.now().plus(margin));
        }
    }

    /** A container whose certificate has less than this left is replaced when idle, before its next command. */
    static final Duration CERT_ROTATION_MARGIN = Duration.ofMinutes(10);

    /** The sweep rotates the certificate of an idle container this long before it lapses. */
    static final Duration CERT_SWEEP_MARGIN = Duration.ofHours(24);

    /** An operator certificate with less than this left is warned about, once per container. */
    static final Duration CERT_WARN_MARGIN = Duration.ofDays(14);

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    private final HarnessConfig config;
    private final DockerCommandRunner runner;
    private final String envHost;
    private final Kind kind;
    private final Path startupDir;
    private final WorkspaceBackups backups;
    private final Consumer<String> warn;
    private final Map<String, DockerEndpoint> endpoints = new ConcurrentHashMap<>();
    private final Map<String, Container> containers = new ConcurrentHashMap<>();
    /** Docker hosts this node tracked a container on (metrics report 0 for them once empty). */
    private final java.util.Set<String> trackedHosts = ConcurrentHashMap.newKeySet();
    private final Map<String, Object> locks = new ConcurrentHashMap<>();
    private volatile ScheduledExecutorService sweeper;
    private volatile SandboxLeaseStore leases = new InMemorySandboxLeaseStore();
    private volatile Cluster cluster = Cluster.memory(Cluster.randomNodeId(), java.time.Clock.systemUTC());
    /** This node's clock: only for what stays on this node (local last use, throttles); leases use the store's. */
    private volatile java.time.Clock nodeClock = java.time.Clock.systemUTC();
    static final long LEASE_MILLIS = 120_000;
    private static final long BEAT_MILLIS = 15_000;
    private static final long SYNC_WAIT_MILLIS = 10_000;
    /** How long the leader of a docker host keeps the sweep for itself after a pass. */
    static final Duration LEADER_HOLD = Duration.ofMinutes(4);
    /** A container of a dead node unused for this long (store time) is stopped by the leader. */
    static final long DEAD_HOLDER_IDLE_MILLIS = LEASE_MILLIS;
    /** How long a shared over-quota flag lives without a quota check renewing it. */
    private static final Duration QUOTA_FLAG_TTL = Duration.ofMinutes(15);
    private static final String QUOTA_FLAG = "sandbox:over-quota:";
    /** Owner keys ({@code chat/<id>}, {@code user/<id>}) whose workspace is over its quota: file writes are refused. */
    private final java.util.Set<String> overQuota = ConcurrentHashMap.newKeySet();
    /** Containers whose differing settings were already reported as used under another node's lease. */
    private final java.util.Set<String> foreignWarned = ConcurrentHashMap.newKeySet();
    private volatile Consumer<SandboxEvent> events = e -> { };
    private volatile java.util.function.Supplier<java.util.Set<String>> lost = java.util.Set::of;
    /** This deployment's id, carried as the {@code jllm.installation} label and checked by the sweeps; null: none
     * configured (single-installation use, e.g. the CLI), so every container on the host is treated as this one's. */
    private volatile java.util.function.Supplier<String> installationId = () -> null;

    /**
     * Whether file writes are refused: flagged by the quota check of this node or, on a shared cluster, of the node
     * that holds the container (the flag is in the cluster's expiring store, renewed by each check).
     */
    boolean overQuota(String ownerKey) {
        if (overQuota.contains(ownerKey)) return true;
        Cluster cl = cluster;
        if (!cl.shared()) return false;
        try {
            return cl.expiring().get(QUOTA_FLAG + ownerKey).isPresent();
        } catch (RuntimeException e) { // boundary: the cluster backend is down, this node's own flag decides
            log.debug("Shared quota flag of {} not read: {}", ownerKey, e.toString());
            return false;
        }
    }

    void flagOverQuota(String ownerKey, boolean over) {
        if (over) overQuota.add(ownerKey);
        else overQuota.remove(ownerKey);
        Cluster cl = cluster;
        if (!cl.shared()) return;
        try {
            if (over) cl.expiring().put(QUOTA_FLAG + ownerKey, cl.nodeId(), QUOTA_FLAG_TTL);
            else cl.expiring().remove(QUOTA_FLAG + ownerKey);
        } catch (RuntimeException e) { // boundary: the next quota check writes it again
            log.warn("Shared quota flag of {} not written: {}", ownerKey, e.toString());
        }
    }

    private String nodeId() {
        return cluster.nodeId();
    }

    /** Replaces this node's clock (tests of clock skew). */
    void nodeClock(java.time.Clock clock) {
        this.nodeClock = clock;
    }

    /** Where lifecycle events go (audit, metrics); default: nowhere. */
    void onEvent(Consumer<SandboxEvent> events) {
        this.events = events == null ? e -> { } : events;
    }

    private void emit(String action, String container, String user, String detail) {
        try {
            events.accept(new SandboxEvent(action, container, user, detail, perHost()));
        } catch (RuntimeException e) { // boundary: an audit sink never breaks the sandbox
            log.warn("Sandbox event {} failed: {}", action, e.toString());
        }
    }

    /** The containers tracked now per docker host; a host that had some and has none left counts 0. */
    private Map<String, Integer> perHost() {
        Map<String, Integer> out = new java.util.TreeMap<>();
        for (Container c : containers.values()) out.merge(hostKey(c.placement), 1, Integer::sum);
        trackedHosts.addAll(out.keySet());
        for (String h : trackedHosts) out.putIfAbsent(h, 0);
        return out;
    }

    ContainerRegistry(HarnessConfig config, DockerCommandRunner runner, String envHost, Kind kind, Path startupDir,
                      WorkspaceBackups backups, Consumer<String> warn) {
        this.config = config;
        this.runner = runner;
        this.envHost = envHost;
        this.kind = kind;
        this.startupDir = startupDir;
        this.backups = backups;
        this.warn = warn;
    }

    /**
     * Shares the containers with other nodes: their leases and last use go to {@code store}; {@code cluster} names
     * this node, tells which nodes are alive and elects the leader of each docker host's sweep.
     */
    void share(SandboxLeaseStore store, Cluster cluster) {
        this.leases = store;
        this.cluster = cluster;
    }

    SandboxLeaseStore leases() {
        return leases;
    }

    Cluster cluster() {
        return cluster;
    }

    /** Retries a shared-store call with a short backoff for at most 10 s, then fails clearly. */
    private <T> T sync(String what, java.util.function.Supplier<T> call) {
        long end = System.currentTimeMillis() + SYNC_WAIT_MILLIS;
        for (long wait = 200; ; wait = Math.min(wait * 2, 2000)) {
            try {
                return call.get();
            } catch (RuntimeException e) { // boundary: the store may be briefly unreachable
                if (System.currentTimeMillis() + wait > end) {
                    throw new SandboxUnavailableException("The shared sandbox registry is not reachable (" + what + "): "
                            + e.getMessage());
                }
                try {
                    Thread.sleep(wait);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new SandboxUnavailableException("Interrupted while waiting for the shared sandbox registry");
                }
            }
        }
    }

    /**
     * Refuses the use of the containers while this node does not hold its liveness lease in a shared cluster
     * ({@link Cluster#live}): not taken yet, or its id is held by another process.
     */
    private void requireLive() {
        if (!cluster.live()) {
            throw new SandboxUnavailableException("This node is not live in the cluster (its liveness lease is not "
                    + "taken yet, or its node id is held by another process): it uses no sandbox container");
        }
    }

    /** This node uses the container: lease renewed (or taken when free), shared last use recorded. */
    private void heartbeat(Container c, boolean force) {
        requireLive();
        long local = nodeClock.millis();
        if (!force && local - c.beat < BEAT_MILLIS) return;
        Placement p = c.placement;
        sync("lease of " + c.name, () -> {
            // lost to a live node: this one serves the container all the same, the holder reaps it
            if (!leases.renew(p.slotKey(), nodeId(), LEASE_MILLIS)) claim(p);
            leases.touch(p.slotKey());
            return null;
        });
        c.beat = local;
    }

    /** The docker host key of a lease row: {@code default} for the process's own. */
    private static String hostKey(Placement p) {
        return p.dockerHost() == null ? "default" : p.dockerHost();
    }

    /**
     * Takes the lease of the placement: free, expired or already this node's, or held by a node that is dead (its
     * liveness lease expired, shared cluster only). False when a live node holds it, or this node is not live.
     * <p>
     * The owner is the node id, not the process: a restarted node finds its containers again. Two live processes
     * with one id cannot both hold it, since only one of them is live ({@link org.kendar.llm.cluster.NodeLiveness}).
     */
    private boolean claim(Placement p) {
        if (!cluster.live()) return false;
        String key = p.slotKey();
        if (leases.tryAcquire(key, p.name(), hostKey(p), nodeId(), LEASE_MILLIS)) return true;
        Optional<SandboxLeaseStore.Lease> l = leases.get(key);
        if (l.isEmpty()) return leases.tryAcquire(key, p.name(), hostKey(p), nodeId(), LEASE_MILLIS);
        String holder = l.get().nodeId();
        if (!holderDead(holder) || !leases.takeOver(key, holder, nodeId(), LEASE_MILLIS)) return false;
        log.info("Took over the sandbox container {} from node {}, which is no longer alive", p.name(), holder);
        return true;
    }

    /** Whether {@code node} is known to be dead: a shared cluster without its liveness lease. Unknown means alive. */
    private boolean holderDead(String node) {
        Cluster cl = cluster;
        if (!cl.shared() || node.equals(cl.nodeId())) return false;
        try {
            return !cl.alive(node);
        } catch (RuntimeException e) { // boundary: the backend is down, so nothing is taken from anyone
            log.debug("Liveness of node {} unknown: {}", node, e.toString());
            return false;
        }
    }

    /** The live lease of another (live) node on {@code key}, if any. */
    private Optional<SandboxLeaseStore.Lease> foreignLease(String key) {
        Optional<SandboxLeaseStore.Lease> l = leases.get(key);
        if (l.isEmpty() || l.get().nodeId().equals(nodeId())) return Optional.empty();
        long now = leases.now();
        return l.get().live(now) && !holderDead(l.get().nodeId()) ? l : Optional.empty();
    }

    // ── hosts ─────────────────────────────────────────────────────────────────

    /** The docker host of a user: the override when there is one, else the main one. */
    DockerEndpoint endpoint(String host) {
        if (host == null || host.isBlank()) return endpoints.computeIfAbsent("", k -> new DockerEndpoint(config, runner, envHost, false));
        return endpoints.computeIfAbsent(host.strip(), k -> new DockerEndpoint(config, runner, k, true));
    }

    /** The endpoint a backup record names ({@code default} or the override host). */
    DockerEndpoint endpointOfRecord(String hostKey) {
        return "default".equals(hostKey) ? endpoint(null) : endpoint(hostKey);
    }

    DockerEndpoint main() {
        return endpoint(null);
    }

    // ── get-or-start ──────────────────────────────────────────────────────────

    Container current(String key) {
        return containers.get(key);
    }

    Container acquire(Placement p) throws IOException {
        requireLive();
        Container c = containers.get(p.slotKey());
        if (c != null && System.currentTimeMillis() - c.certChecked > 300_000L && tlsMode(c.placement, c.endpoint) == TlsMode.OPERATOR) {
            checkOperatorCert(c);
        }
        if (c != null && !c.certExpiresWithin(CERT_ROTATION_MARGIN)) {
            c.lastUsed = nodeClock.millis();
            heartbeat(c, false);
            return c;
        }
        synchronized (locks.computeIfAbsent(p.slotKey(), k -> new Object())) {
            c = containers.get(p.slotKey());
            if (c != null && c.certExpiresWithin(CERT_ROTATION_MARGIN) && !rotateInPlace(c) && !c.busy()) {
                // fallback: start() recreates the container, the volume of a user stays
                warn.accept("The certificate of sandbox container " + c.name + " expires soon and could not be "
                        + "rotated in place; recreating it. Background processes in it are lost.");
                containers.remove(p.slotKey());
                c.close();
                c = null;
            }
            if (c == null) {
                try {
                    // the lease first: only its holder creates, recreates or starts over a container
                    boolean mine = sync("lease of " + p.name(), () -> claim(p));
                    c = start(p, mine);
                } catch (IOException | RuntimeException e) { // boundary: reported for the alerts, then it goes on to the caller
                    String why = String.valueOf(e.getMessage() == null ? e.toString() : e.getMessage());
                    if (why.length() > 300) why = why.substring(0, 300) + "...";
                    log.warn("Sandbox container creation failed for {} (user {}): {}", p.slotKey(), p.userId(), why);
                    emit("create.failed", p.slotKey(), p.userId(), why);
                    throw e;
                }
                containers.put(p.slotKey(), c);
                emit("start", c.name, p.userId(), "scope " + (p.userScope() ? "user" : "chat") + ", profile "
                        + (p.docker().hardened() ? "hardened" : "standard"));
                scheduleSweep(p.docker().cleanup());
            }
            c.lastUsed = nodeClock.millis();
            heartbeat(c, true);
            return c;
        }
    }

    /**
     * Regenerates the generated certificate of a running container through its daemon and pins the new one: running
     * commands and background processes are untouched (the old connections keep their certificate).
     *
     * @return false when it could not be done (the caller recreates the container when idle)
     */
    /**
     * Operator certificate: reads the expiry from the daemon's health; within {@link #CERT_SWEEP_MARGIN} asks it to
     * reload the files (the operator may have replaced them) and reads it again; warns once when still within
     * {@link #CERT_WARN_MARGIN}. The container is never recreated for it.
     */
    void checkOperatorCert(Container c) {
        c.certChecked = System.currentTimeMillis();
        try {
            java.time.Instant end = certNotAfter(c);
            if (end == null) return;
            if (!end.isAfter(java.time.Instant.now().plus(CERT_SWEEP_MARGIN))) {
                DaemonClient.Response r = c.client.call("POST", "/rotate-cert", null, null, null, Duration.ofSeconds(30),
                        DaemonClient.MAX_CONTROL_RESPONSE);
                if (r.status() == 200) end = java.util.Objects.requireNonNullElse(certNotAfter(c), end);
                else log.warn("Certificate reload of {} answered {}", c.name, r.status());
            }
            if (end.isAfter(java.time.Instant.now().plus(CERT_WARN_MARGIN))) {
                c.certWarned = false;
            } else if (!c.certWarned) {
                c.certWarned = true;
                warn.accept("The TLS certificate of sandbox container " + c.name + " expires at " + end
                        + ". Replace the sandbox.docker.tlsCert / tlsKey files: the daemon reloads them without a restart.");
            }
        } catch (IOException | RuntimeException e) { // boundary: the check is best effort
            log.warn("Certificate expiry check of {} failed: {}", c.name, e.toString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static java.time.Instant certNotAfter(Container c) throws IOException, InterruptedException {
        DaemonClient.Response r = c.client.call("GET", "/health", null, null, null, Duration.ofSeconds(5),
                DaemonClient.MAX_CONTROL_RESPONSE);
        if (r.status() != 200) return null;
        JsonNode n = JSON.readTree(r.text()).path("certNotAfter");
        return n.isTextual() ? java.time.Instant.parse(n.asText()) : null;
    }

    private boolean rotateInPlace(Container c) {
        if (tlsMode(c.placement, c.endpoint) != TlsMode.PINNED) return false;
        try {
            DaemonClient.Response r = c.client.call("POST", "/rotate-cert", null, null, null, Duration.ofSeconds(30),
                    DaemonClient.MAX_CONTROL_RESPONSE);
            if (r.status() != 200) throw new IOException("rotate-cert answered " + r.status());
            AgentCertificate cred = AgentCertificate.read(c.endpoint, c.name, true, Duration.ofSeconds(20));
            if (cred == null || cred.certificate() == null) throw new IOException("the new certificate is unreadable");
            DaemonClient fresh = new DaemonClient(c.placement.docker(), c.endpoint.daemonHost(),
                    c.endpoint.hostPort(c.name), cred.token(), DaemonClient.Tls.pinned(cred.certificate()));
            fresh.call("GET", "/health", null, null, null, Duration.ofSeconds(5), DaemonClient.MAX_CONTROL_RESPONSE);
            c.client = fresh;
            c.certExpiry = cred.certificate().getNotAfter().toInstant();
            emit("rotate-cert", c.name, c.placement.userId(), "rotated in place");
            return true;
        } catch (IOException | RuntimeException e) { // boundary: any failure falls back to recreating
            if (c.busy()) warn.accept("The certificate of sandbox container " + c.name + " expires soon and could not "
                    + "be rotated (" + e.getMessage() + "); it is busy, so it is kept.");
            else log.warn("In-place certificate rotation of {} failed: {}", c.name, e.getMessage());
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    void forget(String key) {
        Container c = containers.remove(key);
        if (c != null) c.close();
        forgetLease(key);
    }

    private void forgetLease(String key) {
        try {
            leases.release(key);
        } catch (RuntimeException e) { // boundary: the row expires by itself
            log.warn("Cannot release the lease of {}: {}", key, e.toString());
        }
    }

    Collection<Container> all() {
        return new ArrayList<>(containers.values());
    }

    /**
     * The container of the placement, reused, started, recreated or created. {@code mine}: this node holds its lease.
     * Without it the container belongs to a live node: it is used as it is, even when made with other settings or by
     * another build (a rolling upgrade), and never removed; when it is missing or does not answer, the holder is
     * waited for (it may be creating it) before this node creates it (Docker's unique name settles a race).
     */
    private Container start(Placement p, boolean mine) throws IOException {
        DockerEndpoint ep = endpoint(p.dockerHost());
        ep.require();
        String wanted = configHash(p);
        JsonNode existing = ep.inspect(p.name());
        if (existing != null) {
            String have = existing.path("Config").path("Labels").path("jllm.config").asText("");
            if (have.equals(wanted) || !mine) {
                if (!have.equals(wanted) && foreignWarned.add(p.name())) {
                    log.info("Sandbox container {} was made with other settings or another build; another node holds "
                            + "its lease, so it is used as it is", p.name());
                }
                boolean started = !existing.path("State").path("Running").asBoolean(false);
                if (started) ep.docker("start", p.name());
                // a daemon just started gets the time of a new container before it is recreated
                Container c = started ? connect(p.name(), p, ep, START_TIMEOUT) : connect(p.name(), p, ep);
                if (c != null) return c;
                if (!mine) return waitForHolder(p, ep);
                warn.accept("Sandbox container " + p.name() + " does not answer (or its certificate expired); "
                        + "recreating it.");
            } else {
                warn.accept("Sandbox container " + p.name() + " was made with other settings (image, limits, profile or "
                        + "mode); recreating it. Background processes and tools installed in it are lost"
                        + (kind == Kind.CLI ? "; project files are not (they are in the mounted directory)." : "."));
            }
            ep.removeContainer(p.name());
        } else if (!mine) {
            Container c = attachWhenReady(p, ep);
            if (c != null) return c;
        }
        return create(p, ep, wanted);
    }

    /** Another live node holds the lease of a container that does not answer yet: waits for it, then gives up. */
    private Container waitForHolder(Placement p, DockerEndpoint ep) throws IOException {
        Container c = attachWhenReady(p, ep);
        if (c != null) return c;
        String holder = leases.get(p.slotKey()).map(SandboxLeaseStore.Lease::nodeId).orElse("?");
        throw new SandboxUnavailableException("The sandbox container " + p.name() + " does not answer and node " + holder
                + " holds it; try again shortly");
    }

    /** Waits up to 10 s for the container to exist and answer; null when it did not. */
    private Container attachWhenReady(Placement p, DockerEndpoint ep) throws IOException {
        long end = nodeClock.millis() + SYNC_WAIT_MILLIS;
        while (true) {
            JsonNode existing = ep.inspect(p.name());
            Container c = existing == null ? null : attach(p, existing);
            if (c != null) return c;
            if (nodeClock.millis() >= end) return null;
            try {
                Thread.sleep(500);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new SandboxUnavailableException("Interrupted while waiting for " + p.name());
            }
        }
    }

    /** The daemon of a running container, over its published port or the exec tunnel; null when it does not answer. */
    private Container connect(String name, Placement p, DockerEndpoint ep) throws IOException {
        return connect(name, p, ep, Duration.ofSeconds(20));
    }

    /** How the daemon of this placement is served: decided from the settings, so also on reattach. */
    enum TlsMode {
        /** plain http: loopback, the exec tunnel, a reverse proxy in front, or {@code allowInsecure} */
        PLAIN,
        /** a generated self-signed certificate, pinned by fingerprint */
        PINNED,
        /** operator-supplied certificate and key ({@code tlsCert} / {@code tlsKey}) */
        OPERATOR
    }

    static TlsMode tlsMode(Placement p, DockerEndpoint ep) {
        HarnessConfig.Docker d = p.docker();
        if (p.noNetwork()) return TlsMode.PLAIN; // the exec tunnel never leaves the machine
        boolean hasCert = d.tlsCert() != null && !d.tlsCert().isBlank();
        if (hasCert != (d.tlsKey() != null && !d.tlsKey().isBlank())) {
            throw new SandboxUnavailableException("sandbox.docker.tlsCert and tlsKey must be set together");
        }
        if (hasCert) return TlsMode.OPERATOR;
        String set = d.remoteHost();
        boolean proxied = set != null && set.strip().toLowerCase(java.util.Locale.ROOT).startsWith("https://");
        if (d.remote() && !d.allowInsecure() && !proxied) return TlsMode.PINNED;
        return TlsMode.PLAIN;
    }

    private Container connect(String name, Placement p, DockerEndpoint ep, Duration wait) throws IOException {
        TlsMode mode = tlsMode(p, ep);
        AgentCertificate cred = AgentCertificate.read(ep, name, mode == TlsMode.PINNED, wait);
        if (cred == null || !cred.validFor(Duration.ofMinutes(10))) return null;
        String token = cred.token();
        ExecTunnel tunnel = null;
        DaemonClient client;
        if (p.noNetwork()) {
            List<String> tail = ExecTunnel.relayCommand(RemoteExecSandboxExecutor.DAEMON_PORT);
            String[] argv = new String[3 + tail.size()];
            argv[0] = "exec";
            argv[1] = "-i";
            argv[2] = name;
            for (int i = 0; i < tail.size(); i++) argv[3 + i] = tail.get(i);
            tunnel = new ExecTunnel(() -> ep.start(argv));
            client = new DaemonClient(p.docker(), "127.0.0.1", tunnel.port(), token);
        } else {
            DaemonClient.Tls tls = mode == TlsMode.PINNED ? DaemonClient.Tls.pinned(cred.certificate())
                    : mode == TlsMode.OPERATOR ? DaemonClient.Tls.OPERATOR : DaemonClient.Tls.AS_SPECIFIED;
            client = new DaemonClient(p.docker(), ep.daemonHost(), ep.hostPort(name), token, tls);
        }
        Container c = new Container(name, client, ep, tunnel, p, nodeClock);
        if (mode == TlsMode.PINNED && cred.certificate() != null) c.certExpiry = cred.certificate().getNotAfter().toInstant();
        if (waitHealthy(c, wait)) return c;
        c.close();
        return null;
    }

    private Container create(Placement p, DockerEndpoint ep, String configHash) throws IOException {
        HarnessConfig.Docker d = p.docker();
        boolean remote = d.remote();
        TlsMode tls = tlsMode(p, ep);
        String bind = AllowedClients.bind(d.bindAddress(), remote);
        String allowed = AllowedClients.join(d.allowedClients());
        if (remote && !p.noNetwork() && tls != TlsMode.PLAIN && allowed.isEmpty() && AllowedClients.isAllInterfaces(bind)) {
            throw new SandboxUnavailableException("The sandbox daemon of " + p.name() + " would listen on all interfaces "
                    + "of the docker host and accept any client. Set sandbox.docker.allowedClients (CIDRs) or a private "
                    + "sandbox.docker.bindAddress; to accept everyone on purpose set allowedClients to 0.0.0.0/0 (and ::/0).");
        }
        if (tls == TlsMode.PINNED && isPlainTcp(ep)) {
            throw new SandboxUnavailableException("DOCKER_HOST " + ep.effectiveHost() + " is plain tcp: the pinned sandbox "
                    + "certificate is read through that channel, so whoever can alter it defeats the pin. Secure the Docker "
                    + "API with TLS (DOCKER_TLS_VERIFY=1) or use ssh://; sandbox.docker.allowInsecure=true accepts it.");
        }
        String image = p.slot() != null ? null : backups.usableImage(p, ep);
        if (image != null) log.info("Restoring {} from the image {}", p.name(), image);
        boolean freshVolume = p.volume() == null || !volumeExists(ep, p.volume());
        List<String> a = new ArrayList<>(List.of("create", "--name", p.name(),
                "--label", "jllm=1", "--label", "jllm.kind=" + kind.label(), "--label", "jllm.owner=" + p.key(),
                "--label", "jllm.scope=" + (p.userScope() ? "user" : "chat"),
                "--label", "jllm.config=" + configHash,
                "--memory", d.memory(), "--cpus", d.cpus(), "--pids-limit", String.valueOf(d.pidsLimit()),
                "--read-only", "--tmpfs", "/tmp:rw,size=64m",
                "--cap-drop", "ALL", "--security-opt", "no-new-privileges",
                "--user", d.user(),
                "-e", "HOME=/tmp", "-e", "JLLM_PORT=" + RemoteExecSandboxExecutor.DAEMON_PORT,
                "-e", "JLLM_BIND=0.0.0.0", "-e", "JLLM_WORKSPACE=" + RemoteExecSandboxExecutor.WORKSPACE,
                "-e", "JLLM_EXTERNAL_LINKS=" + externalLinks().settingValue(),
                // kept equal to what WorkspaceBackups.cap() allows back out, so a backup the quota accepts is never
                // one a restore then refuses: both derive from the same cleanup.maxWorkspaceBytes setting
                "-e", "JLLM_MAX_UPLOAD=" + WorkspaceBackups.cap(d.cleanup().maxWorkspaceBytes())));
        if (tls == TlsMode.PINNED) {
            a.addAll(List.of("-e", "JLLM_TLS=generate", "-e", "JLLM_TLS_DAYS=" + tlsDays(d)));
        }
        if (tls == TlsMode.OPERATOR) {
            // the files are on the docker host; they are mounted read-only, never copied into the container's layers
            a.addAll(List.of("-e", "JLLM_TLS=files", "-e", "JLLM_TLS_CERT=/run/jllm-tls/cert.pem",
                    "-e", "JLLM_TLS_KEY=/run/jllm-tls/key.pem",
                    "-v", d.tlsCert().strip() + ":/run/jllm-tls/cert.pem:ro",
                    "-v", d.tlsKey().strip() + ":/run/jllm-tls/key.pem:ro"));
        }
        if (!allowed.isEmpty()) a.addAll(List.of("-e", "JLLM_ALLOWED_CLIENTS=" + allowed));
        String installation = installationId.get();
        if (installation != null && !installation.isBlank()) a.addAll(List.of("--label", "jllm.installation=" + installation));
        if (p.project() != null) a.addAll(List.of("--label", "jllm.project=" + p.project()));
        if (p.projectPath() != null) a.addAll(List.of("--label", "jllm.path=" + p.projectPath()));
        if (p.userId() != null) a.addAll(List.of("--label", "jllm.user=" + p.userId()));
        if (p.slot() != null) a.addAll(List.of("--label", "jllm.slot=" + p.slot()));
        if (d.hardened()) a.addAll(List.of("--label", "jllm.profile=hardened"));
        String runtime = runtimeArg(d);
        if (!runtime.isEmpty()) a.addAll(List.of("--runtime", runtime));
        String seccomp = seccompProfileArg(d);
        if (!seccomp.isEmpty()) a.addAll(List.of("--security-opt", "seccomp=" + seccomp));
        String apparmor = apparmorProfileArg(d);
        if (!apparmor.isEmpty()) a.addAll(List.of("--security-opt", "apparmor=" + apparmor));
        if (p.noNetwork()) {
            a.addAll(List.of("--network", "none"));
        } else {
            // a network of its own per container (so per user or per chat): never the default bridge shared by all
            ep.ensureNetwork(p.name(), p.key());
            a.addAll(List.of("--network", p.name()));
            a.addAll(List.of("-p", (bind.contains(":") && !bind.startsWith("[") ? "[" + bind + "]" : bind) + "::"
                    + RemoteExecSandboxExecutor.DAEMON_PORT));
        }
        // the daemon script travels in the environment, never as a file of the host the container could reach
        a.addAll(List.of("-e", "JLLM_AGENT_B64=" + agentPayload()));
        if (kind == Kind.CLI && !remote) {
            a.addAll(List.of("-v", DockerHosts.mountSource(startupDir) + ":" + RemoteExecSandboxExecutor.WORKSPACE));
            // after the parent: docker applies the mounts parent first, the child hides that part of it
            a.addAll(ProjectMounts.args(startupDir, RemoteExecSandboxExecutor.WORKSPACE, DockerHosts::mountSource));
        } else if (p.volume() != null) {
            a.addAll(List.of("-v", p.volume() + ":" + RemoteExecSandboxExecutor.WORKSPACE));
        } else {
            a.addAll(List.of("-v", RemoteExecSandboxExecutor.WORKSPACE));
        }
        a.addAll(List.of("-w", RemoteExecSandboxExecutor.WORKSPACE, image != null ? image : d.image(), "python"));
        a.addAll(List.of("-c", "import base64,zlib,os;exec(compile(zlib.decompress(base64.b64decode("
                + "os.environ['JLLM_AGENT_B64'])),'sandbox-agent.py','exec'),{'__name__':'__main__'})"));
        try {
            ep.docker(a.toArray(String[]::new));
        } catch (IOException e) {
            Container other = attachCreatedByOther(p, ep, e);
            if (other != null) return other;
            throw e;
        }
        try {
            if (kind == Kind.WEB || remote) {
                // a fresh volume is owned by root: hand it to the container user before the daemon starts
                ep.docker("run", "--rm", "-u", "0", "--cap-drop", "ALL", "--cap-add", "CHOWN",
                        "--security-opt", "no-new-privileges", "--volumes-from", p.name(), d.image(),
                        "chown", d.user(), RemoteExecSandboxExecutor.WORKSPACE);
            }
            ep.docker("start", p.name());
            Container c = connect(p.name(), p, ep, START_TIMEOUT);
            if (c == null) {
                throw new IOException("The sandbox daemon in " + p.name() + " did not become ready. "
                        + "Does the image have python3 and sh" + (tls == TlsMode.PINNED ? ", openssl and the python "
                        + "ssl module (or use sandbox.docker.tlsCert / tlsKey)" : "") + "? "
                        + (remote ? "A proxy between jllm and the docker host (Docker Desktop, the userland proxy) "
                        + "or sandbox.docker.allowedClients / bindAddress can also refuse the connection. " : "")
                        + ep.logsTail(p.name()));
            }
            if ((remote || kind == Kind.WEB) && freshVolume) upload(c, p);
            return c;
        } catch (IOException | RuntimeException e) { // boundary: remove the container, rethrown unchanged
            try {
                ep.removeContainer(p.name());
                if (freshVolume && p.volume() != null) ep.removeVolume(p.volume());
            } catch (IOException cleanup) { // boundary: the original failure is what the caller needs to see
                log.debug("Cleaning up the failed container {} skipped: {}", p.name(), cleanup.getMessage());
            }
            throw e;
        }
    }

    /**
     * Another node created the container first (Docker names are unique): waits up to 10 s for it to exist and answer,
     * and attaches to it. Null when {@code e} is not a name conflict.
     */
    private Container attachCreatedByOther(Placement p, DockerEndpoint ep, IOException e) throws IOException {
        if (e.getMessage() == null || !e.getMessage().contains("is already in use")) return null;
        Container c = attachWhenReady(p, ep);
        if (c != null) return c;
        throw new SandboxUnavailableException("Another node created the sandbox container " + p.name()
                + " but it did not answer within 10 s");
    }

    private static boolean volumeExists(DockerEndpoint ep, String volume) throws IOException {
        return ep.run("volume", "inspect", volume).exitCode() == 0;
    }

    /** Sends the starting workspace to a container that was just created. */
    private void upload(Container c, Placement p) throws IOException {
        if (p.slot() != null) return; // a dedicated container has no workspace of its own
        WorkspaceBackups.Upload zip = backups.initialWorkspace(p, p.docker().remote());
        if (zip == null) return;
        log.info("Uploading the workspace ({} KB) to {}", zip.size() / 1024, c.name);
        try (zip) {
            DaemonClient.Response r = c.client.post("/setup", () -> {
                try {
                    return zip.source().open();
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            }, zip.size(), "application/zip", TRANSFER_TIMEOUT, DaemonClient.MAX_CONTROL_RESPONSE);
            if (r.status() != 200) throw new IOException("Workspace upload failed: " + r.status() + " " + r.text());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted", e);
        }
    }

    /**
     * Puts a workspace archive in place of what the container holds in {@code dir}: {@code ""} the whole workspace,
     * else one directory right under it (a chat of a {@code user}-scope container). Files made since are removed; the
     * scratchpad and the history, left out of backups, stay.
     */
    void replaceWorkspace(Container c, byte[] zip, String dir) throws IOException {
        log.info("Restoring the workspace{} of {} ({} KB)", dir.isEmpty() ? "" : " directory " + dir, c.name,
                zip.length / 1024);
        try {
            DaemonClient.Response r = c.client.call("POST", "/setup", Map.of("replace", dir), zip, "application/zip",
                    TRANSFER_TIMEOUT, DaemonClient.MAX_CONTROL_RESPONSE);
            if (r.status() != 200) throw new IOException("Workspace restore failed: " + r.status() + " " + r.text());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted", e);
        }
    }

    /**
     * The client of an existing container this registry is not connected to yet (a new session): started if stopped,
     * reached with the token read from it. Null when it does not answer. Unlike {@link #start} it never
     * recreates the container, whatever its settings.
     */
    Container attach(Placement p, JsonNode existing) throws IOException {
        DockerEndpoint ep = endpoint(p.dockerHost());
        if (!existing.path("State").path("Running").asBoolean(false)) ep.docker("start", p.name());
        return connect(p.name(), p, ep);
    }

    private boolean waitHealthy(Container c, Duration max) throws IOException {
        long end = System.nanoTime() + max.toNanos();
        while (System.nanoTime() < end) {
            try {
                if (c.client.call("GET", "/health", null, null, null, Duration.ofSeconds(3),
                        DaemonClient.MAX_CONTROL_RESPONSE).status() == 200) return true;
            } catch (IOException ignored) {
                // not listening yet
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted", e);
            }
            JsonNode st = c.endpoint.inspect(c.name);
            if (st == null || !st.path("State").path("Running").asBoolean(false)) return false;
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted", e);
            }
        }
        return false;
    }

    /** Validity of a generated certificate: the longer of the backup retention and 90 days, at most 398. */
    static int tlsDays(HarnessConfig.Docker d) {
        int retention = d.cleanup() == null ? 0 : d.cleanup().retentionDays();
        return Math.min(398, Math.max(90, retention));
    }

    /** Environment lookup of {@link #isPlainTcp}; replaced by tests only. */
    static volatile java.util.function.UnaryOperator<String> envLookup = System::getenv;

    private static boolean isPlainTcp(DockerEndpoint ep) {
        String h = ep.effectiveHost();
        if (h == null || !h.strip().toLowerCase(java.util.Locale.ROOT).startsWith("tcp://")) return false;
        String verify = envLookup.apply("DOCKER_TLS_VERIFY");
        return verify == null || verify.isBlank() || verify.equals("0");
    }

    // ── removal ───────────────────────────────────────────────────────────────

    /**
     * Removes a container (and its anonymous volume) and forgets it; the named volume of a user stays.
     *
     * @throws IOException the container's removal genuinely failed (not merely that it was already gone)
     */
    void remove(Placement p) throws IOException {
        forget(p.slotKey());
        endpoint(p.dockerHost()).removeContainer(p.name());
        emit("remove", p.name(), p.userId(), "container removed");
    }

    Backup backup(Container c) {
        return backed(c, backups.backup(c.client, c.name, c.endpoint, c.placement));
    }

    private Backup backed(Container c, Backup b) {
        emit("backup", c.name, c.placement.userId(), (b.ok() ? "ok: " : "refused: ") + b.message());
        return b;
    }

    /** A backup that does not refuse a workspace over its quota (the scope migration flags it instead). */
    Backup backupUnbounded(Container c) {
        return backed(c, backups.backup(c.client, c.name, c.endpoint, c.placement, false));
    }

    /** Kills every command running in the container (the daemon's {@code DELETE /exec}); best effort. */
    void stopCommands(Container c) {
        try {
            c.client.call("DELETE", "/exec", null, null, null, Duration.ofSeconds(30), DaemonClient.MAX_CONTROL_RESPONSE);
        } catch (IOException e) {
            log.debug("Stopping the commands of {} skipped: {}", c.name, e.toString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Removes a volume on the docker host of the placement.
     *
     * @throws IOException the volume's removal genuinely failed (not merely that it was already gone)
     */
    void removeVolume(Placement p) throws IOException {
        if (p.volume() != null) endpoint(p.dockerHost()).removeVolume(p.volume());
    }

    // ── sweeps ────────────────────────────────────────────────────────────────

    private void scheduleSweep(HarnessConfig.Cleanup cleanup) {
        if (cleanup == null || cleanup.idleMinutes() <= 0 || sweeper != null) return;
        synchronized (this) {
            if (sweeper != null) return;
            sweeper = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "jllm-sandbox-sweep");
                t.setDaemon(true);
                return t;
            });
            sweeper.scheduleWithFixedDelay(() -> {
                try {
                    sweep();
                } catch (RuntimeException e) { // boundary: the sweep is best effort
                    log.warn("Sandbox sweep failed: {}", e.toString());
                }
            }, SWEEP_PERIOD_SECONDS, SWEEP_PERIOD_SECONDS, TimeUnit.SECONDS);
        }
    }

    void shutdownSweeper() {
        ScheduledExecutorService s = sweeper;
        if (s != null) s.shutdownNow();
    }

    /**
     * Applies the clean-up policy of each container to its idleness: stop it, back it up and remove it, or remove it;
     * warns about a workspace over its quota; deletes the backups whose retention is over. Returns what was done.
     */
    /** {@link #sweep(long)} now, on this node's clock. */
    List<String> sweep() {
        return sweep(nodeClock.millis());
    }

    List<String> sweep(long now) {
        List<String> done = new ArrayList<>();
        // idle times and leases are compared on the store's clock: this node's view of now, moved by the measured
        // difference between the two clocks (zero when the store cannot be read: no lease decision is taken then)
        long offset;
        try {
            offset = leases.now() - nodeClock.millis();
        } catch (RuntimeException e) { // boundary: the sweep is best effort
            log.warn("Sandbox sweep: the lease store does not answer: {}", e.toString());
            offset = 0;
        }
        long storeNow = now + offset;
        for (Container c : all()) {
            if (tlsMode(c.placement, c.endpoint) == TlsMode.OPERATOR) checkOperatorCert(c);
            if (c.certExpiresWithin(CERT_SWEEP_MARGIN)) {
                synchronized (locks.computeIfAbsent(c.placement.slotKey(), k -> new Object())) {
                    if (containers.get(c.placement.slotKey()) == c) rotateInPlace(c);
                }
            }
            HarnessConfig.Cleanup cl = c.placement.docker().cleanup();
            if (cl == null) continue;
            if (c.busy()) { // a running command is never idle: keep the lease and the shared last use fresh
                try {
                    heartbeat(c, true);
                } catch (SandboxUnavailableException e) { // boundary: the sweep is best effort
                    log.warn("{}", e.getMessage());
                }
                continue;
            }
            if (cl.idleMinutes() > 0 && storeNow - lastUsedShared(c, offset) >= cl.idleMinutes() * 60_000L && mayReap(c)) {
                String r = reap(c, cl);
                if (r != null) done.add(r);
            } else if (cl.maxWorkspaceBytes() > 0) {
                checkQuota(c, cl.maxWorkspaceBytes());
            }
        }
        for (String key : backups.expireDue(now, this::endpointOfRecord)) done.add("expired backup " + key);
        if (!done.isEmpty()) emit("sweep", null, null, String.join("; ", done));
        return done;
    }

    /**
     * Takes the lease before stopping or removing: this node may reap when it is free, expired, ours or its holder is
     * dead (or the store cannot tell: then not).
     */
    private boolean mayReap(Container c) {
        try {
            return claim(c.placement);
        } catch (RuntimeException e) { // boundary: unknown means keep the container
            log.warn("Cannot take the lease of {}: {}", c.name, e.toString());
            return false;
        }
    }

    /** Last use by any node, on the store's clock ({@code offset}: store clock minus this node's). */
    private long lastUsedShared(Container c, long offset) {
        long local = c.lastUsed + offset;
        try {
            return leases.get(c.placement.slotKey()).map(l -> Math.max(l.lastUsed(), local)).orElse(local);
        } catch (RuntimeException e) { // boundary: the local value
            return local;
        }
    }

    /**
     * The sweep of the docker hosts, one leader per host ({@link Cluster#runAsLeader} on {@code sandbox-sweep:<host>}):
     * removes the {@code chat}-scope containers of chats that no longer exist and, when {@code userExists} is given,
     * the {@code user}-scope ones of users that no longer exist; a container whose lease a live node holds is never
     * touched. On a shared cluster it also stops the containers whose holder is dead and that nobody used for
     * {@link #DEAD_HOLDER_IDLE_MILLIS}: the lease is taken over first, so one node does it; data and volume stay.
     */
    List<String> sweepHosts(Predicate<String> chatExists, Predicate<String> userExists, Collection<DockerHostSpec> hosts) {
        List<String> done = new java.util.concurrent.CopyOnWriteArrayList<>();
        if (kind != Kind.WEB) return done;
        java.util.Set<String> gone = lostHosts();
        for (DockerEndpoint ep : targets(hosts, false).values()) {
            cluster.runAsLeader("sandbox-sweep:" + ep.key(), LEADER_HOLD, () -> {
                if (gone.contains(ep.key())) {
                    done.addAll(wipeLostHost(ep));
                    return;
                }
                done.addAll(sweepHost(ep, "chat", chatExists));
                if (userExists != null) done.addAll(sweepHost(ep, "user", userExists));
                done.addAll(reapDeadHolders(ep));
            });
        }
        if (!done.isEmpty()) emit("sweep", null, null, String.join("; ", done));
        return done;
    }

    /** The main host, each host given once, and (with {@code used}) the ones this node already talked to. */
    private Map<String, DockerEndpoint> targets(Collection<DockerHostSpec> hosts, boolean used) {
        Map<String, DockerEndpoint> targets = new java.util.LinkedHashMap<>();
        DockerEndpoint mainEp = main();
        targets.put(mainEp.key(), mainEp);
        for (DockerHostSpec h : hosts == null ? List.<DockerHostSpec>of() : hosts) {
            DockerEndpoint ep = endpoint(h.host());
            targets.putIfAbsent(ep.key(), ep);
        }
        if (used) for (DockerEndpoint ep : new ArrayList<>(endpoints.values())) targets.putIfAbsent(ep.key(), ep);
        return targets;
    }

    /** Stops the idle containers of dead nodes on one docker host (shared cluster only). */
    private List<String> reapDeadHolders(DockerEndpoint ep) {
        List<String> done = new ArrayList<>();
        if (!cluster.shared()) return done;
        try {
            long now = leases.now();
            for (SandboxLeaseStore.Lease l : leases.all()) {
                if (l.nodeId().equals(nodeId()) || containers.containsKey(l.ownerKey())) continue;
                if (!endpointOfRecord(l.dockerHost()).key().equals(ep.key())) continue;
                if (now - l.lastUsed() < DEAD_HOLDER_IDLE_MILLIS || !holderDead(l.nodeId())) continue;
                if (!leases.takeOver(l.ownerKey(), l.nodeId(), nodeId(), LEASE_MILLIS)) continue;
                try {
                    ep.run("stop", "-t", "5", l.container());
                    leases.release(l.ownerKey());
                    done.add("stopped " + l.container() + " (node " + l.nodeId() + " is gone)");
                    emit("stop", l.container(), null, "container of dead node " + l.nodeId() + " stopped");
                } catch (IOException | RuntimeException e) { // boundary: kept under this node's lease, retried later
                    log.warn("Cannot stop {} of dead node {}: {}", l.container(), l.nodeId(), e.toString());
                }
            }
        } catch (RuntimeException e) { // boundary: the sweep is best effort
            log.warn("Dead-node sweep of docker host {} skipped: {}", ep.key(), e.toString());
        }
        return done;
    }

    // ── lost docker hosts ─────────────────────────────────────────────────────

    /** The endpoints of the docker hosts an administrator marked lost (see {@link #recoverHost}). */
    void lostHosts(java.util.function.Supplier<java.util.Set<String>> lost) {
        this.lost = lost == null ? java.util.Set::of : lost;
    }

    /**
     * This deployment's id, so two installations sharing a Docker host never collide: carried as the
     * {@code jllm.installation} label of every container made from now on, and checked by the sweeps (a container
     * without it, or with a different one, is left alone). Null (the default): no installation configured, so every
     * container on the host is treated as this one's, as before.
     */
    void installationId(java.util.function.Supplier<String> installationId) {
        this.installationId = installationId == null ? () -> null : installationId;
    }

    /** Whether a container's labels mark it as belonging to this installation; true when none is configured. */
    private boolean ownInstallation(String labels) {
        String id = installationId.get();
        return id == null || id.isBlank() || id.equals(label(labels, "jllm.installation"));
    }

    private java.util.Set<String> lostHosts() {
        try {
            java.util.Set<String> out = new java.util.HashSet<>();
            for (String h : lost.get()) out.add(endpoint(h).key());
            return out;
        } catch (RuntimeException e) { // boundary: unknown means none; the next sweep asks again
            log.warn("Lost docker hosts unknown: {}", e.toString());
            return java.util.Set.of();
        }
    }

    /**
     * A docker host is gone: every lease row on it is released and this node forgets its containers there, without a
     * Docker call (the host does not answer). The next use of each owner creates its container on another host from
     * the owner's newest snapshot. Returns the rows released.
     */
    List<SandboxLeaseStore.Lease> recoverHost(String host) {
        String key = endpoint(host).key();
        forgetHost(host);
        List<SandboxLeaseStore.Lease> released = new ArrayList<>();
        for (SandboxLeaseStore.Lease l : sync("lease rows of " + key, leases::all)) {
            if (!endpointOfRecord(l.dockerHost()).key().equals(key)) continue;
            sync("lease of " + l.container(), () -> {
                leases.release(l.ownerKey());
                return null;
            });
            released.add(l);
        }
        emit("recover", key, null, released.isEmpty() ? "docker host lost: no container on it"
                : "docker host lost: " + released.size() + " container(s) to start again elsewhere");
        return released;
    }

    /** This node closes its connections to the containers on a host (another node recovered it); no Docker call. */
    List<String> forgetHost(String host) {
        String key = endpoint(host).key();
        List<String> gone = new ArrayList<>();
        containers.values().removeIf(c -> {
            boolean there = c.endpoint.key().equals(key);
            if (there) {
                c.close();
                gone.add(c.name);
            }
            return there;
        });
        return gone;
    }

    /**
     * A lost host that answers again: its web sandbox containers, the {@code jllm-*} volumes and the backup images go
     * (their owners were moved to other hosts; what changed on it since their last snapshot is lost). A host that does
     * not answer is skipped.
     */
    private List<String> wipeLostHost(DockerEndpoint ep) {
        List<String> done = new ArrayList<>();
        try {
            if (!answers(ep)) return done;
            for (String name : lines(ep.docker("ps", "-a", "--filter", "label=jllm.kind=web", "--format", "{{.Names}}"))) {
                ep.removeContainer(name);
                done.add("removed " + name + " (lost host " + ep.key() + ")");
            }
            for (String v : lines(ep.docker("volume", "ls", "-q", "--filter", "name=jllm-"))) {
                if (!v.startsWith("jllm-")) continue;
                ep.removeVolume(v);
                done.add("removed volume " + v + " (lost host " + ep.key() + ")");
            }
            for (String image : lines(ep.docker("images", "--filter", "reference=jllm-backup/*", "--format",
                    "{{.Repository}}:{{.Tag}}"))) {
                ep.removeImage(image);
                done.add("removed image " + image + " (lost host " + ep.key() + ")");
            }
        } catch (IOException | RuntimeException e) { // boundary: retried at the next sweep
            log.info("Clean-up of lost docker host {} skipped: {}", ep.key(), e.getMessage());
        }
        if (!done.isEmpty()) emit("sweep", ep.key(), null, String.join("; ", done));
        return done;
    }

    /**
     * Whether a host answers and holds no web sandbox container nor {@code jllm-*} volume (a lost host may be used
     * again only then: a container or volume left on it would draw its owner back to stale files).
     */
    boolean hostEmpty(String host) {
        DockerEndpoint ep = endpoint(host);
        try {
            if (!answers(ep)) return false;
            if (!lines(ep.docker("ps", "-a", "--filter", "label=jllm.kind=web", "--format", "{{.Names}}")).isEmpty()) {
                return false;
            }
            return lines(ep.docker("volume", "ls", "-q", "--filter", "name=jllm-")).stream()
                    .noneMatch(v -> v.startsWith("jllm-"));
        } catch (IOException | RuntimeException e) { // boundary: a host that cannot be listed is not known empty
            log.debug("Docker host {} not listed: {}", ep.key(), e.toString());
            return false;
        }
    }

    /** A fresh probe (not the endpoint's cached one): a lost host may come back, or stay away. */
    private static boolean answers(DockerEndpoint ep) throws IOException {
        DockerCommandRunner.Result r = ep.runWithTimeout(DockerEndpoint.PROBE_TIMEOUT, "version", "--format",
                "{{.Server.Version}}");
        return r.exitCode() == 0 && !r.timedOut();
    }

    private static List<String> lines(String out) {
        List<String> l = new ArrayList<>();
        for (String s : out.split("\\R")) if (!s.isBlank()) l.add(s.strip());
        return l;
    }

    /**
     * Stops, backs up+removes or removes an idle container, under the same per-slot lock {@link #acquire} uses, so a
     * concurrent {@code acquire} of the same slot cannot interleave with it. Re-checks right before removal (and, for
     * {@code backup-remove}, again after the backup, since that can take a while) that the container is still idle and
     * still the one tracked for the slot; aborts (returns null) otherwise, leaving it for the next sweep pass.
     */
    private String reap(Container c, HarnessConfig.Cleanup cl) {
        Placement p = c.placement;
        String action = cl.action() == null ? "stop" : cl.action().toLowerCase(Locale.ROOT);
        synchronized (locks.computeIfAbsent(p.slotKey(), k -> new Object())) {
            if (containers.get(p.slotKey()) != c || c.busy()) return null; // reused or replaced since the sweep checked
            try {
                switch (action) {
                    case "backup-remove" -> {
                        if (kind == Kind.WEB || p.docker().remote()) {
                            Backup b = backup(c);
                            if (!b.ok()) {
                                c.lastUsed = nodeClock.millis(); // retry after another idle period
                                warn.accept(b.message() + " The idle container " + c.name + " was kept.");
                                return null;
                            }
                            log.info(b.message());
                        }
                        if (containers.get(p.slotKey()) != c || c.busy()) return null; // became busy during the backup
                        remove(p);
                        if (p.volume() != null) endpoint(p.dockerHost()).removeVolume(p.volume());
                        return "backed up and removed " + c.name;
                    }
                    case "remove" -> {
                        remove(p);
                        return "removed " + c.name;
                    }
                    default -> {
                        forget(p.slotKey());
                        c.endpoint.run("stop", "-t", "5", c.name);
                        emit("stop", c.name, p.userId(), "idle container stopped");
                        return "stopped " + c.name;
                    }
                }
            } catch (IOException | RuntimeException e) { // boundary: the sweep is best effort
                warn.accept("Cannot " + action + " the idle container " + c.name + ": " + e.getMessage());
                return null;
            }
        }
    }

    private void checkQuota(Container c, long max) {
        try {
            ExecutionResult r = DaemonExec.run(c.client, "du -sb .",
                    RemoteExecSandboxExecutor.WORKSPACE, RemoteExecSandboxExecutor.SCRATCHPAD + "/main", Duration.ofSeconds(60), 0);
            String first = r.stdout().strip().split("\\s+")[0];
            long size = Long.parseLong(first);
            if (size > max) {
                flagOverQuota(c.placement.ownerKey(), true);
                warn.accept("The workspace of " + c.name + " is " + size / 1024 + " KB, over its limit of " + max / 1024
                        + " KB: a backup will be refused and file writes are blocked until it is reduced.");
            } else {
                flagOverQuota(c.placement.ownerKey(), false);
            }
        } catch (IOException | RuntimeException e) { // boundary: the quota check is best effort
            log.debug("Quota check of {} skipped: {}", c.name, e.toString());
        }
    }

    /**
     * Web, at startup: removes the chat-scope containers whose chat no longer exists, on the main docker host and on
     * every host of the allowlist. A host that cannot be reached is skipped with a log line. Returns the names removed.
     */
    List<String> sweepOrphans(Predicate<String> chatExists, Collection<DockerHostSpec> hosts) {
        return sweepLabelled("chat", chatExists, hosts);
    }

    /** As {@link #sweepOrphans} for the user-scope containers whose user no longer exists. */
    List<String> sweepOrphanUsers(Predicate<String> userExists, Collection<DockerHostSpec> hosts) {
        return sweepLabelled("user", userExists, hosts);
    }

    private List<String> sweepLabelled(String scope, Predicate<String> exists, Collection<DockerHostSpec> hosts) {
        List<String> removed = new ArrayList<>();
        if (kind != Kind.WEB) return removed;
        // the main host first, then each allowlisted one once (an endpoint is the docker CLI against that DOCKER_HOST;
        // the host's truststore is for the sandbox daemons and plays no part in ps and rm)
        for (DockerEndpoint ep : targets(hosts, false).values()) removed.addAll(sweepHost(ep, scope, exists));
        return removed;
    }

    private static String label(String labels, String name) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?:^|,)" + java.util.regex.Pattern.quote(name)
                + "=([^,\\s]*)").matcher(labels);
        return m.find() ? m.group(1) : null;
    }

    /**
     * Removes the containers of {@code scope} whose owner does not exist: the chat id ({@code chat}) or the user id of
     * the {@code jllm.user} label, else the owner label ({@code user}). A container whose lease a live node holds is
     * left to that node.
     */
    private List<String> sweepHost(DockerEndpoint ep, String scope, Predicate<String> exists) {
        List<String> removed = new ArrayList<>();
        try {
            ep.reachable();
            // {{.Labels}} is "a=b,c=d": no quotes in the template, which survive neither wsl.exe nor cmd
            String out = ep.docker("ps", "-a", "--filter", "label=jllm.kind=web", "--format", "{{.Names}} {{.Labels}}");
            for (String line : out.split("\\R")) {
                String[] f = line.strip().split("\\s+", 2);
                if (f.length < 2) continue;
                String owner = label(f[1], "jllm.owner");
                if (owner == null) continue;
                // a container of another installation sharing this Docker host is invisible to this sweep: this
                // installation's chat/user ids mean nothing to it, so "exists.test(id)" could never tell them apart
                if (!ownInstallation(f[1])) continue;
                String containerScope = Objects.requireNonNullElse(label(f[1], "jllm.scope"), "chat");
                if (!containerScope.equals(scope)) continue;
                // the owner of a user container is the user id made safe for a docker name (hashed when it is not):
                // the jllm.user label keeps the id itself
                String id = "user".equals(scope) ? Objects.requireNonNullElse(label(f[1], "jllm.user"), owner) : owner;
                if (exists.test(id)) continue;
                String slot = label(f[1], "jllm.slot");
                Optional<SandboxLeaseStore.Lease> held = foreignLease(slot == null ? owner : owner + "#" + slot);
                if (held.isPresent()) {
                    log.info("Orphan sandbox container {} kept: node {} holds its lease", f[0], held.get().nodeId());
                    continue;
                }
                ep.removeContainer(f[0]);
                forgetLease(slot == null ? owner : owner + "#" + slot);
                removed.add(f[0]);
            }
        } catch (IOException | RuntimeException e) { // boundary: the sweep is best effort, the other hosts go on
            log.info("Orphan sweep of docker host {} skipped: {}", ep.key(), e.getMessage());
        }
        return removed;
    }

    /**
     * A user was disabled: kills the commands running in their containers and stops the containers (on the main host,
     * the hosts given and the ones already used); workspaces, volumes and backups stay, the next start of the user
     * (after enabling) finds them. Returns the names stopped.
     */
    List<String> stopUser(String userId, Collection<DockerHostSpec> hosts) {
        List<String> stopped = new ArrayList<>();
        Map<String, DockerEndpoint> targets = targets(hosts, true);
        for (Container c : all()) {
            if (userId.equals(c.placement.userId())) stopCommands(c);
        }
        containers.values().removeIf(c -> {
            boolean mine = userId.equals(c.placement.userId());
            if (mine) {
                c.close();
                forgetLease(c.placement.slotKey());
            }
            return mine;
        });
        for (DockerEndpoint ep : targets.values()) {
            try {
                ep.reachable();
                // {{.Labels}} is "a=b,c=d": no quotes in the template, which survive neither wsl.exe nor cmd
                String out = ep.docker("ps", "--filter", "label=jllm.user=" + userId, "--format", "{{.Names}} {{.Labels}}");
                for (String line : out.split("\\R")) {
                    String[] f = line.strip().split("\\s+", 2);
                    if (f.length < 2 || !ownInstallation(f[1])) continue; // another installation's container, left alone
                    ep.run("stop", "-t", "2", f[0]);
                    stopped.add(f[0]);
                }
            } catch (IOException | RuntimeException e) { // boundary: the other hosts go on
                log.debug("Docker part of stopping {} on {} skipped: {}", userId, ep.key(), e.getMessage());
                stopped.add("host " + ep.key() + " unreachable, skipped");
            }
        }
        emit("stop", userId, userId, stopped.isEmpty() ? "no running container" : "user disabled, stopped: " + String.join("; ", stopped));
        return stopped;
    }

    /**
     * A user was dropped: removes their containers, volumes, backups, snapshots and image records, whatever the scope.
     * Returns what was removed.
     *
     * @throws RuntimeException a container or volume genuinely failed to be removed; see {@link #dropUser(String,
     *                          Collection, Collection)}
     */
    List<String> dropUser(String userId) {
        return dropUser(userId, List.of(), List.of());
    }

    /**
     * As {@link #dropUser(String)}, also on every host of the allowlist given (the main host and the ones already used
     * are always covered), and with the snapshots, step links, quota flags and lease rows of the user's chats
     * {@code chatIds} (a {@code chat}-scope workspace is kept under its chat, not its user).
     *
     * @throws RuntimeException a container or volume genuinely failed to be removed (as opposed to a host that could
     *                          not be reached, which is reported in the returned list instead): the user's data may
     *                          not be fully gone, so the caller (the user-drop lifecycle step) must not treat this as
     *                          success. Everything that could be removed still was: nothing is abandoned mid-way.
     */
    List<String> dropUser(String userId, Collection<String> chatIds, Collection<DockerHostSpec> hosts) {
        List<String> removed = new ArrayList<>();
        List<String> failures = new ArrayList<>();
        String installation = installationId.get();
        // the same key RemoteExecSandboxExecutor.placementOf computed for this user's container/volume at creation
        String safe = installation == null ? Placement.safe(userId) : Placement.scoped(installation, userId);
        Map<String, DockerEndpoint> targets = targets(hosts, true);
        for (DockerEndpoint ep : targets.values()) {
            try {
                ep.reachable();
                // {{.Labels}} is "a=b,c=d": no quotes in the template, which survive neither wsl.exe nor cmd
                String out = ep.docker("ps", "-a", "--filter", "label=jllm.user=" + userId, "--format", "{{.Names}} {{.Labels}}");
                for (String line : out.split("\\R")) {
                    String[] f = line.strip().split("\\s+", 2);
                    if (f.length < 2 || !ownInstallation(f[1])) continue; // another installation's container, left alone
                    try {
                        ep.removeContainer(f[0]);
                        removed.add(f[0]);
                    } catch (IOException e) { // a real removal failure, not merely a host that is unreachable
                        String msg = f[0] + " on " + ep.key() + " not removed: " + e.getMessage();
                        removed.add(msg);
                        failures.add(msg);
                    }
                }
            } catch (IOException | RuntimeException e) { // boundary: dropping goes on with the other hosts and the files
                log.debug("Docker part of dropping {} on {} skipped: {}", userId, ep.key(), e.getMessage());
                removed.add("host " + ep.key() + " unreachable, skipped");
            }
        }
        containers.values().removeIf(c -> {
            boolean mine = userId.equals(c.placement.userId());
            if (mine) {
                c.close();
                forgetLease(c.placement.slotKey());
            }
            return mine;
        });
        for (DockerEndpoint ep : targets.values()) {
            try {
                ep.reachable();
            } catch (IOException | RuntimeException e) { // boundary: an unreachable host, already reported above
                log.debug("Volume drop of {} on {} skipped: {}", userId, ep.key(), e.getMessage());
                continue;
            }
            try {
                ep.removeVolume("jllm-" + safe);
            } catch (IOException e) { // a real removal failure: reported and causes the drop to fail, not swallowed
                String msg = "volume jllm-" + safe + " on " + ep.key() + " not removed: " + e.getMessage();
                removed.add(msg);
                failures.add(msg);
            }
        }
        for (String key : new ArrayList<>(backups.store().keys())) {
            Optional<BackupRecord> r = backups.store().get(key);
            boolean mine = key.equals("user/" + userId) || (r.isPresent() && userId.equals(r.get().userId()));
            if (mine) {
                backups.expire(key, this::endpointOfRecord);
                removed.add("backup " + key);
            }
        }
        // the snapshots without a backup record (per-step ones) and their step links: of the user and of each chat
        List<String> owners = new ArrayList<>();
        owners.add("user/" + userId);
        for (String c : chatIds) owners.add("chat/" + c);
        for (String key : owners) {
            int n = backups.forgetSnapshots(key);
            if (n > 0) removed.add(n + " snapshot(s) of " + key);
            flagOverQuota(key, false);
        }
        for (String c : chatIds) backups.snapshots().links().deleteChat(c);
        // the lease rows of the user's containers, also those another node or no node holds (Docker is done above)
        java.util.Set<String> keys = new java.util.HashSet<>(chatIds);
        keys.add(safe);
        for (SandboxLeaseStore.Lease l : sync("lease rows of " + userId, leases::all)) {
            int hash = l.ownerKey().indexOf('#');
            if (keys.contains(hash < 0 ? l.ownerKey() : l.ownerKey().substring(0, hash))) {
                sync("lease of " + l.container(), () -> {
                    leases.release(l.ownerKey());
                    return null;
                });
            }
        }
        emit("drop", userId, userId, removed.isEmpty() ? "nothing left to remove" : String.join("; ", removed));
        if (!failures.isEmpty()) {
            throw new RuntimeException("Dropping " + userId + " left data behind: " + String.join("; ", failures));
        }
        return removed;
    }

    /**
     * Another node stopped or dropped a user: this node forgets the user's containers (closes its tunnels and
     * clients) without touching Docker or the leases, which that node already handled. Returns the names forgotten.
     */
    List<String> forgetUser(String userId) {
        List<String> gone = new ArrayList<>();
        containers.values().removeIf(c -> {
            boolean mine = userId.equals(c.placement.userId());
            if (mine) {
                c.close();
                gone.add(c.name);
            }
            return mine;
        });
        overQuota.remove("user/" + userId);
        return gone;
    }

    // ── static clean-up (CLI flags) ───────────────────────────────────────────

    /** Removes the containers matching a {@code docker ps} filter among the jllm ones. Returns the names removed. */
    static List<String> removeAll(HarnessConfig config, DockerCommandRunner runner, String filter) throws IOException {
        String bin = config.sandbox().docker().binary();
        try {
            DockerCommandRunner.Result ps = runner.run(
                    List.of(bin, "ps", "-a", "--filter", "label=jllm=1", "--filter", filter, "--format", "{{.Names}}"),
                    DockerEndpoint.CONTROL_TIMEOUT);
            if (ps.exitCode() != 0) throw new IOException("docker ps failed: " + ps.stderr().strip());
            List<String> removed = new ArrayList<>();
            for (String name : ps.stdout().split("\\R")) {
                if (name.isBlank()) continue;
                DockerCommandRunner.Result rm = runner.run(List.of(bin, "rm", "-f", "-v", name.strip()),
                        DockerEndpoint.CONTROL_TIMEOUT);
                if (rm.exitCode() == 0) {
                    removed.add(name.strip());
                    runner.run(List.of(bin, "network", "rm", name.strip()), DockerEndpoint.CONTROL_TIMEOUT);
                }
            }
            return removed;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted", e);
        }
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    /** What the daemon does with a link that leaves the workspace: the web host never follows one. */
    private ExternalLinks externalLinks() {
        return kind == Kind.WEB ? ExternalLinks.NONE : config.externalLinks();
    }

    /** Hash of what a container is made of; a different value recreates a reused container. */
    /** The validated {@code --runtime} name; empty when the Docker default applies. */
    static String runtimeArg(HarnessConfig.Docker d) {
        String r = d.runtime() == null ? "" : d.runtime().strip();
        if (!r.isEmpty() && !r.matches("[A-Za-z0-9_.-]+")) {
            throw new SandboxUnavailableException("Invalid sandbox.docker.runtime '" + r + "': only letters, digits, "
                    + "'_', '.' and '-' are allowed (e.g. runsc, kata).");
        }
        return r;
    }

    /**
     * The seccomp profile path as given, trimmed; empty when Docker's default seccomp profile applies. Not
     * validated beyond trimming: the file lives wherever the container is created, possibly a remote Docker host
     * jllm cannot inspect, so existence cannot be checked here.
     */
    static String seccompProfileArg(HarnessConfig.Docker d) {
        return d.seccompProfile() == null ? "" : d.seccompProfile().strip();
    }

    /** The validated AppArmor profile name; empty when no profile is requested. */
    static String apparmorProfileArg(HarnessConfig.Docker d) {
        String r = d.apparmorProfile() == null ? "" : d.apparmorProfile().strip();
        if (!r.isEmpty() && !r.matches("[A-Za-z0-9_.-]+")) {
            throw new SandboxUnavailableException("Invalid sandbox.docker.apparmorProfile '" + r + "': only letters, "
                    + "digits, '_', '.' and '-' are allowed (e.g. jllm-sandbox); load it on the Docker host first "
                    + "with apparmor_parser -r -W.");
        }
        return r;
    }

    private String configHash(Placement p) throws IOException {
        HarnessConfig.Docker d = p.docker();
        return Placement.hash(String.join("|", d.image(), d.memory(), d.cpus(), String.valueOf(d.pidsLimit()), d.user(),
                "daemon", String.valueOf(d.remote()), externalLinks().settingValue(), agentHash(),
                tlsMode(p, null).name(), String.valueOf(d.tlsCert()), String.valueOf(d.tlsKey()),
                AllowedClients.bind(d.bindAddress(), d.remote()), AllowedClients.join(d.allowedClients()),
                d.hardened() ? "hardened" : "standard", String.valueOf(p.noNetwork()), "own-network")
                + (runtimeArg(d).isEmpty() ? "" : "|runtime=" + runtimeArg(d))
                + (seccompProfileArg(d).isEmpty() ? "" : "|seccomp=" + seccompProfileArg(d))
                + (apparmorProfileArg(d).isEmpty() ? "" : "|apparmor=" + apparmorProfileArg(d))).substring(0, 12);
    }

    private static volatile String agentHash;

    static String agentHash() throws IOException {
        if (agentHash == null) agentHash = Placement.hash(new String(agentBytes(), StandardCharsets.UTF_8));
        return agentHash;
    }

    private static byte[] agentBytes() throws IOException {
        try (InputStream in = RemoteExecSandboxExecutor.class.getResourceAsStream(AGENT_RESOURCE)) {
            if (in == null) throw new IOException("Missing resource " + AGENT_RESOURCE);
            return in.readAllBytes();
        }
    }

    private static String agentPayload() throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        try (java.util.zip.DeflaterOutputStream z = new java.util.zip.DeflaterOutputStream(out)) {
            z.write(agentBytes());
        }
        return java.util.Base64.getEncoder().encodeToString(out.toByteArray());
    }
}
