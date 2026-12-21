package org.kendar.llm.harness.sandbox;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.cluster.Cluster;
import org.kendar.llm.harness.HarnessConfig;
import org.kendar.llm.harness.sandbox.RemoteExecSandboxExecutorTest.FakeDocker;
import org.kendar.llm.harness.sandbox.SandboxLeaseRaceTest.WorldClock;
import org.kendar.llm.snapshot.LocalSnapshotStore;
import org.kendar.llm.snapshot.SnapshotKeys;
import org.kendar.llm.snapshot.SnapshotLinks;
import org.kendar.llm.snapshot.Snapshots;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A docker host that is lost: its owners start again on another host from their newest snapshot, the other nodes
 * forget its containers, and once it answers again the sweep empties it. A dropped user leaves no snapshot, step link
 * or lease row, whoever holds the row and whether or not a backup record names the snapshot.
 */
class LostHostAndUserDropTest {

    private static final Duration T = Duration.ofSeconds(30);
    private static final String H1 = "unix:///run/h1.sock";
    private static final String H2 = "unix:///run/h2.sock";

    /** One fake docker per host, chosen by the {@code -H} of the command; a host in {@link #down} does not answer. */
    static final class Hosts implements DockerCommandRunner {
        final Map<String, FakeDocker> byHost = new ConcurrentHashMap<>();
        final Set<String> down = ConcurrentHashMap.newKeySet();
        final List<List<String>> calls = new CopyOnWriteArrayList<>();

        private static String host(List<String> argv) {
            return argv.size() > 2 && argv.get(1).equals("-H") ? argv.get(2) : "";
        }

        private static List<String> rest(List<String> argv) {
            if (host(argv).isEmpty()) return argv;
            List<String> out = new ArrayList<>();
            out.add(argv.get(0));
            out.addAll(argv.subList(3, argv.size()));
            return out;
        }

        @Override
        public Result run(List<String> argv, Duration timeout) throws IOException, InterruptedException {
            calls.add(argv);
            String h = host(argv);
            if (down.contains(h)) return new Result("", "Cannot connect to the Docker daemon at " + h, 1, false);
            return byHost.get(h).run(rest(argv), timeout);
        }

        @Override
        public Process start(List<String> argv) throws IOException {
            String h = host(argv);
            if (down.contains(h)) throw new IOException("Cannot connect to the Docker daemon at " + h);
            return byHost.get(h).start(rest(argv));
        }
    }

    @TempDir
    Path tmp;
    final WorldClock world = new WorldClock();
    final SandboxLeaseStore store = new InMemorySandboxLeaseStore(world);
    final Hosts hosts = new Hosts();
    final DockerHostSpec h1 = new DockerHostSpec("h1", H1, null, null, false);
    final DockerHostSpec h2 = new DockerHostSpec("h2", H2, null, null, false);
    volatile List<DockerHostSpec> pool;
    Snapshots snapshots;
    HarnessConfig config;

    @BeforeEach
    void setUp() throws Exception {
        Assumptions.assumeTrue(TestPython.available(), "python needed (python, python3 or py)");
        System.setProperty("jllm.home", tmp.resolve("home").toString());
        hosts.byHost.put("", new FakeDocker(tmp.resolve("main")));
        hosts.byHost.put(H1, new FakeDocker(tmp.resolve("h1")));
        hosts.byHost.put(H2, new FakeDocker(tmp.resolve("h2")));
        pool = List.of(h1, h2);
        snapshots = new Snapshots(new LocalSnapshotStore(tmp.resolve("snapshots"),
                SnapshotKeys.loadOrCreate(tmp.resolve("snapshot-key"))), null, SnapshotLinks.memory());
        config = HarnessConfig.defaults().withDocker(new SandboxPolicy(null, null, null, null, null, null,
                null, new HarnessConfig.Cleanup(5, "stop", 0, 0, 0, 0), null).over(HarnessConfig.defaults().sandbox().docker()));
    }

    @AfterEach
    void tearDown() {
        hosts.byHost.values().forEach(FakeDocker::stopDaemon);
        System.clearProperty("jllm.home");
    }

    private RemoteExecSandboxExecutor node(String id, Function<String, String> userOf) throws IOException {
        Path base = Files.createDirectories(tmp.resolve("web"));
        return new RemoteExecSandboxExecutor(config, hosts, null, new ChatDirLayout(base),
                RemoteExecSandboxExecutor.Kind.WEB, base, userOf, null, null, snapshots)
                .shareRegistry(store, Cluster.memory(id, world)).nodeClock(world).placementPool(() -> pool);
    }

    @Test
    void theOwnersOfALostHostStartOnAnotherHostFromTheirNewestSnapshot() throws Exception {
        Assumptions.assumeTrue(has("sh", "-c", "true"), "sh needed");
        RemoteExecSandboxExecutor a = node("A", null);
        RemoteExecSandboxExecutor b = node("B", null);
        store.tryAcquire("busy", "jllm-web-busy", H2, "Z", ContainerRegistry.LEASE_MILLIS); // h2 is the busier
        assertEquals(0, a.execute("chat-1", "echo kept > f.txt", T).exitCode());
        assertEquals(H1, store.get("chat-1").orElseThrow().dockerHost());
        assertEquals("kept", b.execute("chat-1", "cat f.txt", T).stdout().strip(), "B serves the container too");
        assertEquals(SnapshotOutcome.TAKEN, a.snapshot("chat-1", 2, "run-end"));
        String snapshot = snapshots.store().latest("chat/chat-1").orElseThrow().id();
        a.execute("chat-1", "echo later > g.txt", T); // after the snapshot: lost with the host

        // h1 is gone: the admin marks it lost (out of the pool) and recovers it on node A
        hosts.down.add(H1);
        hosts.byHost.get(H1).stopDaemonKeepContainer();
        pool = List.of(h2);
        List<RemoteExecSandboxExecutor.Recovered> moved = a.recoverHost(H1);
        assertEquals(List.of(new RemoteExecSandboxExecutor.Recovered("chat/chat-1", "jllm-web-chat-1", snapshot)), moved);
        assertTrue(store.get("chat-1").isEmpty(), "the lease row on the lost host is released");
        assertTrue(store.get("busy").isPresent(), "rows on other hosts stay");
        assertEquals(List.of("jllm-web-chat-1"), b.forgetHost(H1), "the other node forgets its connection");

        assertEquals("kept", b.execute("chat-1", "cat f.txt", T).stdout().strip(), "restored from the snapshot");
        assertNotEquals(0, b.execute("chat-1", "cat g.txt", T).exitCode(), "what came after the snapshot is lost");
        assertEquals(H2, store.get("chat-1").orElseThrow().dockerHost());
        assertEquals("kept", a.execute("chat-1", "cat f.txt", T).stdout().strip(), "A finds it on h2");
        assertEquals(1, hosts.byHost.get(H2).count("create"), "one container on the new host");
    }

    @Test
    void aLostHostThatAnswersAgainIsEmptiedByTheSweepAndOnlyThenIsEmpty() throws Exception {
        RemoteExecSandboxExecutor a = node("A", null).lostHosts(() -> Set.of(H1));
        FakeDocker old = hosts.byHost.get(H1);
        old.listing = "jllm-web-chat-1\n";
        hosts.down.add(H1);
        assertFalse(a.hostEmpty(H1), "a host that does not answer is not known empty");
        assertTrue(a.sweepHosts(c -> true, null, List.of(h1, h2)).isEmpty(), "skipped while it does not answer");
        hosts.down.remove(H1);
        world.advance(Duration.ofMinutes(5)); // the leader hold of the first pass ends
        List<String> done = a.sweepHosts(c -> true, null, List.of(h1, h2));
        assertTrue(done.contains("removed jllm-web-chat-1 (lost host " + H1 + ")"), done.toString());
        assertTrue(old.calls.stream().anyMatch(c -> c.size() > 2 && c.get(1).equals("rm") && c.contains("jllm-web-chat-1")));
        assertTrue(hosts.byHost.get(H2).calls.stream().noneMatch(c -> c.size() > 1 && c.get(1).equals("rm")),
                "a host that is not lost is swept as usual");
        assertFalse(a.hostEmpty(H1), "the fake still lists the container");
        old.listing = "";
        assertTrue(a.hostEmpty(H1));
    }

    @Test
    void aDroppedUserLeavesNoSnapshotLinkNorLeaseRow() throws Exception {
        RemoteExecSandboxExecutor a = node("A", chat -> "u1");
        a.execute("chat-1", "echo x > x.txt", T);
        assertEquals(SnapshotOutcome.TAKEN, a.snapshot("chat-1", 1, "step"));
        snapshots.store().save("user/u1", zip()); // a per-step snapshot of a user-scope workspace: no backup record
        store.tryAcquire("u1", "jllm-web-user-u1", "default", "Z", ContainerRegistry.LEASE_MILLIS); // another node's
        store.tryAcquire("chat-2", "jllm-web-chat-2", "default", "Z", ContainerRegistry.LEASE_MILLIS); // not the user's
        assertFalse(snapshots.links().ofChat("chat-1").isEmpty());

        List<String> removed = a.dropUser("u1", List.of("chat-1"), List.of());
        assertTrue(removed.stream().anyMatch(r -> r.contains("snapshot(s) of chat/chat-1")), removed.toString());
        assertTrue(removed.stream().anyMatch(r -> r.contains("snapshot(s) of user/u1")), removed.toString());
        assertEquals(Set.of(), snapshots.store().owners());
        assertTrue(snapshots.links().ofChat("chat-1").isEmpty());
        assertTrue(store.get("chat-1").isEmpty() && store.get("u1").isEmpty());
        assertTrue(store.get("chat-2").isPresent(), "another owner's row stays");
        assertTrue(a.dropUser("u1", List.of("chat-1"), List.of()).stream().noneMatch(r -> r.contains("snapshot")),
                "idempotent");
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

    private static ByteArrayInputStream zip() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(bytes)) {
            z.putNextEntry(new ZipEntry("a.txt"));
            z.write("a".getBytes(StandardCharsets.UTF_8));
            z.closeEntry();
        }
        return new ByteArrayInputStream(bytes.toByteArray());
    }
}
