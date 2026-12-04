package org.kendar.llm.harness.sandbox;

import com.fasterxml.jackson.databind.JsonNode;
import org.kendar.llm.harness.HarnessConfig;
import org.kendar.llm.harness.sandbox.RemoteExecSandboxExecutor.Kind;
import org.kendar.llm.harness.sandbox.WorkspaceBackups.Backup;
import org.kendar.llm.harness.tools.ExternalLinks;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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
        volatile long lastUsed = System.currentTimeMillis();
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
            lastUsed = System.currentTimeMillis();
        }

        /** The command ended: the idle period starts now. */
        void end() {
            lastUsed = System.currentTimeMillis();
            running.decrementAndGet();
        }

        /** Whether a command is running in it. */
        boolean busy() {
            return running.get() > 0;
        }

        Container(String name, DaemonClient client, DockerEndpoint endpoint, ExecTunnel tunnel, Placement placement) {
            this.name = name;
            this.client = client;
            this.endpoint = endpoint;
            this.tunnel = tunnel;
            this.placement = placement;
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
    private final Map<String, Object> locks = new ConcurrentHashMap<>();
    private volatile ScheduledExecutorService sweeper;
    private volatile SandboxLeaseStore leases = new InMemorySandboxLeaseStore();
    private volatile String nodeId = UUID.randomUUID().toString();
    static final long LEASE_MILLIS = 120_000;
    private static final long BEAT_MILLIS = 15_000;
    private static final long SYNC_WAIT_MILLIS = 10_000;
    /** Owner keys ({@code chat/<id>}, {@code user/<id>}) whose workspace is over its quota: file writes are refused. */
    private final java.util.Set<String> overQuota = ConcurrentHashMap.newKeySet();
    private volatile Consumer<SandboxEvent> events = e -> { };

    boolean overQuota(String ownerKey) {
        return overQuota.contains(ownerKey);
    }

    void flagOverQuota(String ownerKey, boolean over) {
        if (over) overQuota.add(ownerKey);
        else overQuota.remove(ownerKey);
    }

    /** Where lifecycle events go (audit, metrics); default: nowhere. */
    void onEvent(Consumer<SandboxEvent> events) {
        this.events = events == null ? e -> { } : events;
    }

    private void emit(String action, String container, String user, String detail) {
        try {
            events.accept(new SandboxEvent(action, container, user, detail, containers.size()));
        } catch (RuntimeException e) { // boundary: an audit sink never breaks the sandbox
            log.warn("Sandbox event {} failed: {}", action, e.toString());
        }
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

    /** Shares the containers with other nodes: their leases and last use go to {@code store}. */
    void share(SandboxLeaseStore store, String node) {
        this.leases = store;
        this.nodeId = node;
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

    /** This node uses the container: lease renewed (or taken when free), shared last use recorded. */
    private void heartbeat(Container c, boolean force) {
        long now = System.currentTimeMillis();
        if (!force && now - c.beat < BEAT_MILLIS) return;
        Placement p = c.placement;
        sync("lease of " + c.name, () -> {
            if (!leases.renew(p.key(), nodeId, now, LEASE_MILLIS)) {
                // lost to a live node: this one serves the container all the same, the holder reaps it
                leases.tryAcquire(p.key(), c.name, p.dockerHost() == null ? "default" : p.dockerHost(), nodeId, now,
                        LEASE_MILLIS);
            }
            leases.touch(p.key(), now);
            return null;
        });
        c.beat = now;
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
        Container c = containers.get(p.key());
        if (c != null && System.currentTimeMillis() - c.certChecked > 300_000L && tlsMode(c.placement, c.endpoint) == TlsMode.OPERATOR) {
            checkOperatorCert(c);
        }
        if (c != null && !c.certExpiresWithin(CERT_ROTATION_MARGIN)) {
            c.lastUsed = System.currentTimeMillis();
            heartbeat(c, false);
            return c;
        }
        synchronized (locks.computeIfAbsent(p.key(), k -> new Object())) {
            c = containers.get(p.key());
            if (c != null && c.certExpiresWithin(CERT_ROTATION_MARGIN) && !rotateInPlace(c) && !c.busy()) {
                // fallback: start() recreates the container, the volume of a user stays
                warn.accept("The certificate of sandbox container " + c.name + " expires soon and could not be "
                        + "rotated in place; recreating it. Background processes in it are lost.");
                containers.remove(p.key());
                c.close();
                c = null;
            }
            if (c == null) {
                try {
                    c = start(p);
                } catch (IOException | RuntimeException e) { // boundary: reported for the alerts, then it goes on to the caller
                    String why = String.valueOf(e.getMessage() == null ? e.toString() : e.getMessage());
                    if (why.length() > 300) why = why.substring(0, 300) + "...";
                    log.warn("Sandbox container creation failed for {} (user {}): {}", p.key(), p.userId(), why);
                    emit("create.failed", p.key(), p.userId(), why);
                    throw e;
                }
                containers.put(p.key(), c);
                emit("start", c.name, p.userId(), "scope " + (p.userScope() ? "user" : "chat") + ", profile "
                        + (p.docker().hardened() ? "hardened" : "standard"));
                scheduleSweep(p.docker().cleanup());
            }
            c.lastUsed = System.currentTimeMillis();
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

    private Container start(Placement p) throws IOException {
        DockerEndpoint ep = endpoint(p.dockerHost());
        ep.require();
        String wanted = configHash(p);
        JsonNode existing = ep.inspect(p.name());
        if (existing != null) {
            String have = existing.path("Config").path("Labels").path("jllm.config").asText("");
            if (have.equals(wanted)) {
                if (!existing.path("State").path("Running").asBoolean(false)) ep.docker("start", p.name());
                Container c = connect(p.name(), p, ep);
                if (c != null) return c;
                warn.accept("Sandbox container " + p.name() + " does not answer (or its certificate expired); "
                        + "recreating it.");
            } else {
                warn.accept("Sandbox container " + p.name() + " was made with other settings (image, limits, profile or "
                        + "mode); recreating it. Background processes and tools installed in it are lost"
                        + (kind == Kind.CLI ? "; project files are not (they are in the mounted directory)." : "."));
            }
            ep.removeContainer(p.name());
        }
        return create(p, ep, wanted);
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
        Container c = new Container(name, client, ep, tunnel, p);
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
        String image = backups.usableImage(p, ep);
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
                "-e", "JLLM_EXTERNAL_LINKS=" + externalLinks().settingValue()));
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
        if (p.project() != null) a.addAll(List.of("--label", "jllm.project=" + p.project()));
        if (p.projectPath() != null) a.addAll(List.of("--label", "jllm.path=" + p.projectPath()));
        if (p.userId() != null) a.addAll(List.of("--label", "jllm.user=" + p.userId()));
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
            ep.removeContainer(p.name());
            throw e;
        }
    }

    /**
     * Another node created the container first (Docker names are unique): waits up to 10 s for it to exist and answer,
     * and attaches to it. Null when {@code e} is not a name conflict.
     */
    private Container attachCreatedByOther(Placement p, DockerEndpoint ep, IOException e) throws IOException {
        if (e.getMessage() == null || !e.getMessage().contains("is already in use")) return null;
        long end = System.currentTimeMillis() + SYNC_WAIT_MILLIS;
        while (true) {
            JsonNode existing = ep.inspect(p.name());
            Container c = existing == null ? null : attach(p, existing);
            if (c != null) return c;
            if (System.currentTimeMillis() >= end) {
                throw new SandboxUnavailableException("Another node created the sandbox container " + p.name()
                        + " but it did not answer within 10 s");
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new SandboxUnavailableException("Interrupted while waiting for " + p.name());
            }
        }
    }

    private static boolean volumeExists(DockerEndpoint ep, String volume) {
        try {
            return ep.run("volume", "inspect", volume).exitCode() == 0;
        } catch (IOException e) {
            return false;
        }
    }

    /** Sends the starting workspace to a container that was just created. */
    private void upload(Container c, Placement p) throws IOException {
        WorkspaceBackups.Upload zip = backups.initialWorkspace(p, p.docker().remote());
        if (zip == null) return;
        log.info("Uploading the workspace ({} KB) to {}", zip.size() / 1024, c.name);
        try {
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

    /** Removes a container (and its anonymous volume) and forgets it; the named volume of a user stays. */
    void remove(Placement p) {
        forget(p.key());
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

    /** Removes a volume on the docker host of the placement. */
    void removeVolume(Placement p) {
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
                    sweep(System.currentTimeMillis());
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
    List<String> sweep(long now) {
        List<String> done = new ArrayList<>();
        for (Container c : all()) {
            if (tlsMode(c.placement, c.endpoint) == TlsMode.OPERATOR) checkOperatorCert(c);
            if (c.certExpiresWithin(CERT_SWEEP_MARGIN)) {
                synchronized (locks.computeIfAbsent(c.placement.key(), k -> new Object())) {
                    if (containers.get(c.placement.key()) == c) rotateInPlace(c);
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
            if (cl.idleMinutes() > 0 && mayReap(c, now) && now - lastUsedShared(c) >= cl.idleMinutes() * 60_000L) {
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

    /** Whether this node may reap: the lease is free, expired or ours (or the store cannot tell: then not). */
    private boolean mayReap(Container c, long now) {
        try {
            return leases.get(c.placement.key()).map(l -> l.nodeId().equals(nodeId) || l.leaseUntil() < now)
                    .orElse(true);
        } catch (RuntimeException e) { // boundary: unknown means keep the container
            log.warn("Cannot read the lease of {}: {}", c.name, e.toString());
            return false;
        }
    }

    /** Last use by any node. */
    private long lastUsedShared(Container c) {
        try {
            return leases.get(c.placement.key()).map(l -> Math.max(l.lastUsed(), c.lastUsed)).orElse(c.lastUsed);
        } catch (RuntimeException e) { // boundary: the local value
            return c.lastUsed;
        }
    }

    private String reap(Container c, HarnessConfig.Cleanup cl) {
        Placement p = c.placement;
        String action = cl.action() == null ? "stop" : cl.action().toLowerCase(Locale.ROOT);
        try {
            switch (action) {
                case "backup-remove" -> {
                    if (kind == Kind.WEB || p.docker().remote()) {
                        Backup b = backup(c);
                        if (!b.ok()) {
                            c.lastUsed = System.currentTimeMillis(); // retry after another idle period
                            warn.accept(b.message() + " The idle container " + c.name + " was kept.");
                            return null;
                        }
                        log.info(b.message());
                    }
                    remove(p);
                    if (p.volume() != null) endpoint(p.dockerHost()).removeVolume(p.volume());
                    return "backed up and removed " + c.name;
                }
                case "remove" -> {
                    remove(p);
                    return "removed " + c.name;
                }
                default -> {
                    forget(p.key());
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
        Map<String, DockerEndpoint> targets = new java.util.LinkedHashMap<>();
        DockerEndpoint mainEp = main();
        targets.put(mainEp.key(), mainEp);
        for (DockerHostSpec h : hosts == null ? List.<DockerHostSpec>of() : hosts) {
            DockerEndpoint ep = endpoint(h.host());
            targets.putIfAbsent(ep.key(), ep);
        }
        for (DockerEndpoint ep : targets.values()) removed.addAll(sweepHost(ep, scope, exists));
        return removed;
    }

    private List<String> sweepHost(DockerEndpoint ep, String scope, Predicate<String> exists) {
        List<String> removed = new ArrayList<>();
        try {
            ep.reachable();
            // {{.Labels}} is "a=b,c=d": no quotes in the template, which survive neither wsl.exe nor cmd
            String out = ep.docker("ps", "-a", "--filter", "label=jllm.kind=web", "--format", "{{.Names}} {{.Labels}}");
            java.util.regex.Pattern owner = java.util.regex.Pattern.compile("jllm\\.owner=([^,\\s]*)");
            java.util.regex.Pattern sc = java.util.regex.Pattern.compile("jllm\\.scope=([^,\\s]*)");
            for (String line : out.split("\\R")) {
                String[] f = line.strip().split("\\s+", 2);
                if (f.length < 2) continue;
                java.util.regex.Matcher m = owner.matcher(f[1]);
                if (!m.find()) continue;
                java.util.regex.Matcher s = sc.matcher(f[1]);
                String containerScope = s.find() ? s.group(1) : "chat";
                if (containerScope.equals(scope) && !exists.test(m.group(1))) {
                    ep.removeContainer(f[0]);
                    removed.add(f[0]);
                }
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
        Map<String, DockerEndpoint> targets = new java.util.LinkedHashMap<>();
        DockerEndpoint mainEp = main();
        targets.put(mainEp.key(), mainEp);
        for (DockerHostSpec h : hosts == null ? List.<DockerHostSpec>of() : hosts) {
            DockerEndpoint ep = endpoint(h.host());
            targets.putIfAbsent(ep.key(), ep);
        }
        for (DockerEndpoint ep : new ArrayList<>(endpoints.values())) targets.putIfAbsent(ep.key(), ep);
        for (Container c : all()) {
            if (userId.equals(c.placement.userId())) stopCommands(c);
        }
        containers.values().removeIf(c -> {
            boolean mine = userId.equals(c.placement.userId());
            if (mine) {
                c.close();
                forgetLease(c.placement.key());
            }
            return mine;
        });
        for (DockerEndpoint ep : targets.values()) {
            try {
                ep.reachable();
                String out = ep.docker("ps", "--filter", "label=jllm.user=" + userId, "--format", "{{.Names}}");
                for (String name : out.split("\\R")) {
                    if (name.isBlank()) continue;
                    ep.run("stop", "-t", "2", name.strip());
                    stopped.add(name.strip());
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
     * A user was dropped: removes their containers, volumes, backups, tarballs and image records, whatever the scope.
     * Returns what was removed.
     */
    List<String> dropUser(String userId) {
        return dropUser(userId, List.of());
    }

    /** As {@link #dropUser(String)}, also on every host of the allowlist given (the main host and the ones already used are always covered). */
    List<String> dropUser(String userId, Collection<DockerHostSpec> hosts) {
        List<String> removed = new ArrayList<>();
        String safe = Placement.safe(userId);
        Map<String, DockerEndpoint> targets = new java.util.LinkedHashMap<>();
        DockerEndpoint mainEp = main();
        targets.put(mainEp.key(), mainEp);
        for (DockerHostSpec h : hosts == null ? List.<DockerHostSpec>of() : hosts) {
            DockerEndpoint ep = endpoint(h.host());
            targets.putIfAbsent(ep.key(), ep);
        }
        for (DockerEndpoint ep : new ArrayList<>(endpoints.values())) targets.putIfAbsent(ep.key(), ep);
        for (DockerEndpoint ep : targets.values()) {
            try {
                ep.reachable();
                String out = ep.docker("ps", "-a", "--filter", "label=jllm.user=" + userId, "--format", "{{.Names}}");
                for (String name : out.split("\\R")) {
                    if (name.isBlank()) continue;
                    ep.removeContainer(name.strip());
                    removed.add(name.strip());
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
                forgetLease(c.placement.key());
            }
            return mine;
        });
        for (DockerEndpoint ep : targets.values()) ep.removeVolume("jllm-" + safe);
        for (String key : new ArrayList<>(backups.store().keys())) {
            Optional<BackupRecord> r = backups.store().get(key);
            boolean mine = key.equals("user/" + userId) || (r.isPresent() && userId.equals(r.get().userId()));
            if (mine) {
                backups.expire(key, this::endpointOfRecord);
                removed.add("backup " + key);
            }
        }
        overQuota.removeIf(k -> k.equals("user/" + userId));
        emit("drop", userId, userId, removed.isEmpty() ? "nothing left to remove" : String.join("; ", removed));
        return removed;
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
