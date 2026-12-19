package org.kendar.llm.harness.sandbox;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.cluster.Cluster;
import org.kendar.llm.cluster.memory.MemoryClusterEvents;
import org.kendar.llm.cluster.memory.MemoryClusterSignals;
import org.kendar.llm.cluster.memory.MemoryExpiringStore;
import org.kendar.llm.cluster.memory.MemoryLeaseLock;
import org.kendar.llm.cluster.memory.MemorySharedCounters;
import org.kendar.llm.harness.HarnessConfig;
import org.kendar.llm.harness.sandbox.RemoteExecSandboxExecutorTest.FakeDocker;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Several nodes (executors) sharing one lease store and one docker: create race, shared last use, lease expiry on the
 * store's clock, no recreate under a live foreign lease, takeover from a dead node, the leader sweep of the docker
 * hosts, restart under the same node id, shared quota flag, user forget, placement, and certificate rotation.
 */
class SandboxLeaseRaceTest {

    private static final Duration T = Duration.ofSeconds(30);

    /** The world's time: the lease store's clock. Nodes read it with their own skew. */
    static final class WorldClock extends Clock {
        volatile long millis = System.currentTimeMillis();
        final long skew;
        final WorldClock world;

        WorldClock() {
            this(null, 0);
        }

        private WorldClock(WorldClock world, long skew) {
            this.world = world;
            this.skew = skew;
        }

        /** A node clock {@code skew} ms off this one. */
        WorldClock skewed(long skew) {
            return new WorldClock(this, skew);
        }

        void advance(Duration d) {
            millis += d.toMillis();
        }

        @Override
        public long millis() {
            return world == null ? millis : world.millis + skew;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis());
        }
    }

    @TempDir
    Path tmp;
    FakeDocker docker;
    final WorldClock world = new WorldClock();
    final SandboxLeaseStore store = new InMemorySandboxLeaseStore(world);
    // one shared cluster backend for every node (what Redis is in production)
    final MemoryLeaseLock locks = new MemoryLeaseLock(world);
    final MemoryExpiringStore expiring = new MemoryExpiringStore(world);
    final MemorySharedCounters counters = new MemorySharedCounters(world);
    final MemoryClusterEvents events = new MemoryClusterEvents(world);
    HarnessConfig config;


    @BeforeEach
    void setUp() throws Exception {
        Assumptions.assumeTrue(TestPython.available(), "python needed (python, python3 or py)");
        Assumptions.assumeTrue(has("sh", "-c", "true"), "sh needed");
        System.setProperty("jllm.home", tmp.resolve("home").toString());
        docker = new FakeDocker(tmp.resolve("ws"));
        config = HarnessConfig.defaults().withDocker(new SandboxPolicy(null, null, null, null, null, null,
                null, new HarnessConfig.Cleanup(5, "stop", 0, 0, 0, 0), null).over(HarnessConfig.defaults().sandbox().docker()));
    }

    @AfterEach
    void tearDown() {
        if (docker != null) docker.stopDaemon();
        System.clearProperty("jllm.home");
        ContainerRegistry.envLookup = System::getenv;
    }

    private static boolean has(String... cmd) {
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    /** A cluster on the shared backend (as Redis would be): liveness and leaders are seen by every node. */
    private Cluster shared(String id) {
        return new Cluster(id, "test", expiring, counters, locks, events, new MemoryClusterSignals(id), null, null, null);
    }

    /** The node holds its liveness lease (as {@code NodeLiveness} does), for a day of the moving clock. */
    private void live(Cluster c) {
        assertTrue(locks.acquire("node:" + c.nodeId(), c.nodeId() + "#test", Duration.ofDays(1)));
    }

    /** The node stops: its liveness lease is gone. */
    private void dies(String id) {
        assertTrue(locks.release("node:" + id, id + "#test"));
    }

    private RemoteExecSandboxExecutor node(String id) throws Exception {
        return node(Cluster.memory(id, world), config, world);
    }

    private RemoteExecSandboxExecutor node(Cluster cluster, HarnessConfig cfg, Clock clock) throws Exception {
        return node(cluster, cfg, clock, null);
    }

    private RemoteExecSandboxExecutor node(Cluster cluster, HarnessConfig cfg, Clock clock,
                                           java.util.function.Function<String, String> userOf) throws Exception {
        Path base = Files.createDirectories(tmp.resolve("web"));
        return new RemoteExecSandboxExecutor(cfg, docker, null, new ChatDirLayout(base),
                RemoteExecSandboxExecutor.Kind.WEB, base, userOf, null, null, null)
                .shareRegistry(store, cluster).nodeClock(clock);
    }

    @Test
    void secondCreateConflictsAndAttachesInsteadOfFailing() throws Exception {
        RemoteExecSandboxExecutor a = node("A");
        docker.conflictOnCreate = true;
        assertEquals("hi", a.execute("chat-1", "echo hi", T).stdout().strip());
        assertEquals(1, docker.count("create"));
        assertEquals("A", store.get("chat-1").orElseThrow().nodeId());
    }

    @Test
    void anotherNodesUseKeepsTheContainerAndTheSweepWaitsForTheSharedIdleTime() throws Exception {
        RemoteExecSandboxExecutor a = node("A");
        RemoteExecSandboxExecutor b = node("B");
        a.execute("chat-1", "true", T);
        b.execute("chat-1", "true", T);
        assertEquals(1, docker.count("create"), "B serves the container of A");
        assertEquals("A", store.get("chat-1").orElseThrow().nodeId(), "A keeps the lease");
        world.advance(Duration.ofMinutes(4));
        b.execute("chat-1", "true", T); // B used it recently
        world.advance(Duration.ofMinutes(2));
        assertTrue(a.sweep().isEmpty(), "shared last use is recent");
        world.advance(Duration.ofMinutes(4));
        assertEquals(List.of("stopped jllm-web-chat-1"), a.sweep());
        assertTrue(store.get("chat-1").isEmpty(), "reaping releases the row");
    }

    @Test
    void aNodeOnlyReapsWhenTheLeaseIsFreeExpiredOrItsOwn() throws Exception {
        RemoteExecSandboxExecutor a = node("A");
        RemoteExecSandboxExecutor b = node("B");
        a.execute("chat-1", "true", T);
        b.execute("chat-1", "true", T);
        world.advance(Duration.ofMinutes(10));
        assertTrue(store.tryAcquire("chat-1", "jllm-web-chat-1", "default", "A", ContainerRegistry.LEASE_MILLIS));
        world.advance(Duration.ofMinutes(1));
        assertTrue(b.sweep().isEmpty(), "A holds a live lease");
        world.advance(Duration.ofMinutes(2));
        assertEquals(List.of("stopped jllm-web-chat-1"), b.sweep(), "lease expired");
    }

    @Test
    void leasesRunOnTheStoresClockWhateverTheNodesClockSays() throws Exception {
        // A's clock is an hour ahead: under its own clock its lease would block B for an hour
        RemoteExecSandboxExecutor a = node(Cluster.memory("A", world), config, world.skewed(3_600_000));
        RemoteExecSandboxExecutor b = node(Cluster.memory("B", world), config, world.skewed(-120_000));
        a.execute("chat-1", "true", T);
        long until = store.get("chat-1").orElseThrow().leaseUntil();
        assertEquals(world.millis() + ContainerRegistry.LEASE_MILLIS, until, "the store's clock, not A's");
        world.advance(Duration.ofMinutes(3));
        b.execute("chat-1", "true", T);
        assertEquals("B", store.get("chat-1").orElseThrow().nodeId(), "A's lease ran out on the store's clock");
        // A (an hour ahead) sweeps: idle time and lease are compared on the store's clock
        world.advance(Duration.ofMinutes(2));
        assertTrue(a.sweep().isEmpty(), "B used it two minutes ago (store time)");
        world.advance(Duration.ofMinutes(4));
        assertEquals(List.of("stopped jllm-web-chat-1"), a.sweep());
    }

    @Test
    void aContainerUnderALiveForeignLeaseIsUsedAsItIsNeverRecreated() throws Exception {
        RemoteExecSandboxExecutor a = node("A");
        // B runs another build or other settings: its config hash differs
        HarnessConfig other = config.withDocker(config.sandbox().docker().toBuilder().memory("768m").build());
        RemoteExecSandboxExecutor b = node(Cluster.memory("B", world), other, world);
        a.execute("chat-1", "echo a > a.txt", T);
        assertEquals("a", b.execute("chat-1", "cat a.txt", T).stdout().strip(), "B uses A's container");
        assertEquals(1, docker.count("create"));
        assertEquals(0, docker.count("rm"), "nothing removed under A's live lease");
        // once nobody holds it, a node with the other settings recreates it
        world.advance(Duration.ofMinutes(3));
        RemoteExecSandboxExecutor b2 = node(Cluster.memory("B", world), other, world);
        assertEquals(0, b2.execute("chat-1", "true", T).exitCode());
        assertEquals(2, docker.count("create"), "recreated by the lease holder");
    }

    @Test
    void theLeaseOfADeadNodeIsTakenAtOnceAndALiveOnesIsNot() throws Exception {
        Cluster ca = shared("A");
        RemoteExecSandboxExecutor a = node(ca, config, world);
        a.execute("chat-1", "true", T);
        live(ca);
        RemoteExecSandboxExecutor b = node(shared("B"), config, world);
        b.execute("chat-1", "true", T);
        assertEquals("A", store.get("chat-1").orElseThrow().nodeId(), "A is alive");
        dies("A"); // A stops: its liveness lease is gone
        RemoteExecSandboxExecutor b2 = node(shared("B"), config, world);
        b2.execute("chat-1", "true", T);
        assertEquals("B", store.get("chat-1").orElseThrow().nodeId(), "taken without waiting for the lease to expire");
        assertEquals(1, docker.count("create"));
    }

    @Test
    void aProcessThatIsNotLiveUsesNoContainerAndTakesNoLease() throws Exception {
        Cluster ca = shared("A");
        RemoteExecSandboxExecutor a = node(ca, config, world);
        a.execute("chat-1", "true", T);
        live(ca); // the live process of node A
        Cluster second = shared("A"); // another process started with the same id
        org.kendar.llm.cluster.NodeLiveness l = new org.kendar.llm.cluster.NodeLiveness(second); // not started: not live
        try {
            RemoteExecSandboxExecutor b = node(second, config, world);
            var e = assertThrows(RuntimeException.class, () -> b.execute("chat-2", "true", T));
            assertTrue(String.valueOf(e.getMessage()).contains("not live"), e.toString());
            assertTrue(store.get("chat-2").isEmpty(), "no lease taken");
            assertThrows(RuntimeException.class, () -> b.execute("chat-1", "true", T), "nor the containers of A used");
            assertEquals("A", store.get("chat-1").orElseThrow().nodeId());
            assertEquals(1, docker.count("create"));
        } finally {
            l.close();
        }
    }

    @Test
    void theLeaderStopsTheIdleContainersOfDeadNodes() throws Exception {
        Cluster ca = shared("A");
        node(ca, config, world).execute("chat-1", "true", T);
        live(ca);
        RemoteExecSandboxExecutor b = node(shared("B"), config, world);
        world.advance(Duration.ofMinutes(3));
        assertTrue(b.sweepHosts(c -> true, null, List.of()).isEmpty(), "A is alive");
        dies("A");
        world.advance(Duration.ofMinutes(5)); // the leader hold of B's first pass ends
        assertEquals(List.of("stopped jllm-web-chat-1 (node A is gone)"), b.sweepHosts(c -> true, null, List.of()));
        assertTrue(store.get("chat-1").isEmpty());
        assertTrue(docker.calls.stream().anyMatch(c -> c.size() > 2 && c.get(1).equals("stop")
                && c.contains("jllm-web-chat-1")));
    }

    @Test
    void theHostSweepRunsOnOneLeaderAndSparesContainersUnderALiveForeignLease() throws Exception {
        Cluster ca = shared("A");
        live(ca);
        docker.listing = "jllm-web-chat-9 jllm=1,jllm.kind=web,jllm.owner=chat-9,jllm.scope=chat\n"
                + "jllm-web-user-u1 jllm=1,jllm.kind=web,jllm.owner=u1,jllm.scope=user,jllm.user=u1\n";
        assertTrue(store.tryAcquire("chat-9", "jllm-web-chat-9", "default", "A", ContainerRegistry.LEASE_MILLIS));
        RemoteExecSandboxExecutor b = node(shared("B"), config, world);
        RemoteExecSandboxExecutor c = node(shared("C"), config, world);
        assertEquals(List.of("jllm-web-user-u1"), b.sweepHosts(id -> false, id -> false, List.of()),
                "the chat container is A's: only the user's goes");
        assertTrue(c.sweepHosts(id -> false, id -> false, List.of()).isEmpty(), "B leads this period");
        dies("A");
        world.advance(Duration.ofMinutes(5));
        assertTrue(b.sweepHosts(id -> false, null, List.of()).contains("jllm-web-chat-9"), "A is gone");
    }

    @Test
    void aRestartedNodeReattachesFromTheRowAndTheLabelsAlone() throws Exception {
        node("A").execute("chat-1", "echo kept > k.txt", T);
        java.util.function.Predicate<List<String>> readsSecret = c -> c.stream().anyMatch(s -> s.startsWith("/dev/shm/jllm/"));
        long tokenReads = docker.calls.stream().filter(readsSecret).count();
        // the same node id after a restart: nothing in memory, the row says the lease is its own
        RemoteExecSandboxExecutor again = node("A");
        assertEquals("kept", again.execute("chat-1", "cat k.txt", T).stdout().strip());
        assertEquals(1, docker.count("create"), "reused");
        assertEquals("A", store.get("chat-1").orElseThrow().nodeId());
        assertTrue(docker.calls.stream().filter(readsSecret).count() > tokenReads,
                "the token is read again from the container");
    }

    @Test
    void aQuotaFlagOfOneNodeBlocksWritesOnTheOthers() throws Exception {
        RemoteExecSandboxExecutor a = node(shared("A"), config, world);
        RemoteExecSandboxExecutor b = node(shared("B"), config, world);
        a.registry().flagOverQuota("chat/chat-1", true);
        var e = assertThrows(IllegalArgumentException.class, () -> b.files("chat-1", "main").writeTarget("f.txt", false));
        assertTrue(e.getMessage().contains("over its size limit"), e.getMessage());
        a.registry().flagOverQuota("chat/chat-1", false);
        assertNotNull(b.files("chat-1", "main").writeTarget("f.txt", false));
    }

    @Test
    void forgettingAUserTouchesNeitherDockerNorTheLeases() throws Exception {
        RemoteExecSandboxExecutor a = node(Cluster.memory("A", world), config, world, chat -> "u1");
        a.execute("chat-1", "true", T);
        long calls = docker.calls.size();
        assertEquals(List.of("jllm-web-chat-1"), a.forgetUser("u1"));
        assertNull(a.containerOf("chat-1"));
        assertEquals(calls, docker.calls.size(), "no docker call");
        assertTrue(store.get("chat-1").isPresent());
    }

    @Test
    void usersWithoutOverrideGoToTheLeastLoadedHostAndStayThere() throws Exception {
        DockerHostSpec h1 = new DockerHostSpec("h1", "tcp://10.0.0.1:2376", null, null, false);
        DockerHostSpec h2 = new DockerHostSpec("h2", "tcp://10.0.0.2:2376", null, null, false);
        RemoteExecSandboxExecutor a = node("A").placementPool(() -> List.of(h1, h2));
        store.tryAcquire("x1", "c1", h1.host(), "Z", ContainerRegistry.LEASE_MILLIS);
        store.tryAcquire("x2", "c2", h1.host(), "Z", ContainerRegistry.LEASE_MILLIS);
        store.tryAcquire("y1", "c3", h2.host(), "Z", ContainerRegistry.LEASE_MILLIS);
        assertEquals(h2.host(), a.placement("chat-1").dockerHost(), "h2 has fewer containers");
        store.tryAcquire("y2", "c4", h2.host(), "Z", ContainerRegistry.LEASE_MILLIS);
        store.tryAcquire("y3", "c5", h2.host(), "Z", ContainerRegistry.LEASE_MILLIS);
        assertEquals(h2.host(), a.placement("chat-1").dockerHost(), "chosen once, it stays");
        assertEquals(h1.host(), a.placement("chat-2").dockerHost());
        // another node finds the owner where its lease row says
        store.tryAcquire("chat-3", "jllm-web-chat-3", h2.host(), "Z", ContainerRegistry.LEASE_MILLIS);
        assertEquals(h2.host(), node("B").placementPool(() -> List.of(h1, h2)).placement("chat-3").dockerHost());
    }

    @Test
    void aCertificateRotatedByOneNodeIsPickedUpByTheOther() throws Exception {
        Assumptions.assumeTrue(has("openssl", "version"), "openssl needed for the TLS of a remote daemon");
        HarnessConfig remote = config.withDockerRemote(true, "127.0.0.1");
        ContainerRegistry.envLookup = k -> k.equals("DOCKER_TLS_VERIFY") ? "1" : System.getenv(k);
        remote = remote.withDocker(remote.sandbox().docker().toBuilder()
                .allowedClients(List.of("127.0.0.0/8", "10.0.0.0/8")).build());
        Path base = Files.createDirectories(tmp.resolve("web"));
        RemoteExecSandboxExecutor a = new RemoteExecSandboxExecutor(remote, docker, "tcp://10.9.9.9:2375",
                new ChatDirLayout(base), RemoteExecSandboxExecutor.Kind.WEB, base, null, null, null, null)
                .shareRegistry(store, Cluster.memory("A", world));
        RemoteExecSandboxExecutor b = new RemoteExecSandboxExecutor(remote, docker, "tcp://10.9.9.9:2375",
                new ChatDirLayout(base), RemoteExecSandboxExecutor.Kind.WEB, base, null, null, null, null)
                .shareRegistry(store, Cluster.memory("B", world));
        assertEquals("a", a.execute("chat-1", "echo a", T).stdout().strip());
        assertEquals("b", b.execute("chat-1", "echo b", T).stdout().strip());
        ContainerRegistry.Container mine = b.containerOf("chat-1");
        var old = AgentCertificate.read(mine.endpoint, mine.name, true, Duration.ofSeconds(5));
        a.containerOf("chat-1").certExpiry = Instant.now().plusSeconds(60); // A rotates it in place
        assertEquals("a2", a.execute("chat-1", "echo a2", T).stdout().strip());
        assertEquals(1, docker.count("create"), "rotated, not recreated");
        // B's next connection still pins the old certificate (a pooled one may have hidden it)
        mine.client = new DaemonClient(mine.placement.docker(), mine.endpoint.daemonHost(),
                mine.endpoint.hostPort(mine.name), old.token(), DaemonClient.Tls.pinned(old.certificate()));
        ExecutionResult r = b.execute("chat-1", "echo b2", T);
        assertEquals("b2", r.stdout().strip(), r.stderr());
        assertNotSame(mine, b.containerOf("chat-1"), "B connected again and pinned the new certificate");
        assertEquals(1, docker.count("create"));
    }
}
