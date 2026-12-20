package org.kendar.llm.harness.sandbox;

import org.junit.jupiter.api.AfterEach;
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
import org.kendar.llm.harness.testsupport.docker.DockerEndpoints;
import org.kendar.llm.harness.testsupport.docker.RequiresDocker;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Two harness nodes on one real Docker host, sharing a lease store and a cluster backend (in this JVM): no double
 * create, no foreign sweep, no foreign recreate, takeover after the lease expires. Skipped without Docker.
 */
@RequiresDocker
class TwoNodeDockerAcceptanceTest {

    private static final Duration T = Duration.ofSeconds(120);

    @TempDir
    Path tmp;
    HarnessConfig config;
    DockerCommandRunner docker;
    final AtomicInteger creates = new AtomicInteger();
    final SandboxLeaseRaceTest.WorldClock world = new SandboxLeaseRaceTest.WorldClock();
    final SandboxLeaseStore store = new InMemorySandboxLeaseStore(world);
    final MemoryLeaseLock locks = new MemoryLeaseLock(world);
    final MemoryExpiringStore expiring = new MemoryExpiringStore(world);
    final MemorySharedCounters counters = new MemorySharedCounters(world);
    final MemoryClusterEvents events = new MemoryClusterEvents(world);
    final String chat = "acc-" + UUID.randomUUID().toString().substring(0, 8);
    final List<RemoteExecSandboxExecutor> nodes = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        System.setProperty("jllm.home", tmp.resolve("home").toString());
        ProcessDockerCommandRunner real = new ProcessDockerCommandRunner();
        DockerEndpoints.Endpoint endpoint = DockerEndpoints.require();
        List<String> ins = endpoint.cliArgs();
        docker = new DockerCommandRunner() {
            private List<String> wrap(List<String> argv) {
                List<String> a = new ArrayList<>();
                a.add(argv.get(0));
                a.addAll(ins);
                a.addAll(argv.subList(1, argv.size()));
                return a;
            }

            @Override
            public Result run(List<String> argv, Duration timeout) throws IOException, InterruptedException {
                Result r = real.run(wrap(argv), timeout);
                if (argv.size() > 1 && argv.get(1).equals("create") && r.exitCode() == 0) creates.incrementAndGet();
                return r;
            }

            @Override
            public Process start(List<String> argv) throws IOException {
                return real.start(wrap(argv));
            }
        };
        config = HarnessConfig.defaults().withDockerRemote(true, endpoint.publishedHost());
        var d = config.sandbox().docker();
        config = config.withDocker(d.toBuilder().allowInsecure(true).tlsCert("").tlsKey("").bindAddress("")
                .allowedClients(List.of()).cleanup(new HarnessConfig.Cleanup(5, "stop", 0, 0, 0, 0)).build());
    }

    @AfterEach
    void tearDown() throws Exception {
        nodes.forEach(RemoteExecSandboxExecutor::close);
        if (docker != null) {
            docker.run(List.of("docker", "rm", "-f", "-v", "jllm-web-" + chat), Duration.ofSeconds(60));
            docker.run(List.of("docker", "network", "rm", "jllm-web-" + chat), Duration.ofSeconds(60));
        }
        System.clearProperty("jllm.home");
    }

    private Cluster cluster(String id) {
        return new Cluster(id, "test", expiring, counters, locks, events, new MemoryClusterSignals(id), null, null, null);
    }

    private RemoteExecSandboxExecutor node(String id, HarnessConfig cfg) throws IOException {
        Path base = Files.createDirectories(tmp.resolve("web-" + id));
        RemoteExecSandboxExecutor n = new RemoteExecSandboxExecutor(cfg, docker, null, new ChatDirLayout(base),
                RemoteExecSandboxExecutor.Kind.WEB, base, null, null, null, null)
                .shareRegistry(store, cluster(id)).nodeClock(world);
        nodes.add(n);
        return n;
    }

    private String containerId() throws Exception {
        return docker.run(List.of("docker", "inspect", "--format", "{{.Id}}", "jllm-web-" + chat), Duration.ofSeconds(30))
                .stdout().strip();
    }

    @Test
    void twoNodesStartingTogetherMakeOneContainer() throws Exception {
        RemoteExecSandboxExecutor a = node("A", config);
        RemoteExecSandboxExecutor b = node("B", config);
        // both alive: a node without its liveness lease is dead, and its lease may be taken over mid-create
        assertTrue(locks.acquire("node:A", "A#test", Duration.ofDays(1)), "A is alive");
        assertTrue(locks.acquire("node:B", "B#test", Duration.ofDays(1)), "B is alive");
        var fa = CompletableFuture.supplyAsync(() -> a.execute(chat, "echo a", T));
        var fb = CompletableFuture.supplyAsync(() -> b.execute(chat, "echo b", T));
        assertEquals("a", fa.join().stdout().strip(), fa.join().stderr());
        assertEquals("b", fb.join().stdout().strip(), fb.join().stderr());
        assertEquals(1, creates.get(), "one container for both nodes");
    }

    @Test
    void noNodeRecreatesOrSweepsAContainerUnderAnotherLiveNodesLease() throws Exception {
        RemoteExecSandboxExecutor a = node("A", config);
        assertTrue(locks.acquire("node:A", "A#test", Duration.ofDays(1)), "A is alive");
        a.execute(chat, "echo kept > k.txt", T);
        String id = containerId();
        // B runs other settings (another build in a rolling upgrade has another config hash too)
        HarnessConfig other = config.withDocker(config.sandbox().docker().toBuilder().memory("768m").build());
        RemoteExecSandboxExecutor b = node("B", other);
        assertEquals("kept", b.execute(chat, "cat k.txt", T).stdout().strip());
        assertEquals(id, containerId(), "not recreated");
        assertFalse(b.sweepHosts(c -> false, null, List.of()).contains("jllm-web-" + chat), "not swept");
        assertEquals(id, containerId());
        // A dies and its lease runs out: B takes the container over
        assertTrue(locks.release("node:A", "A#test"));
        world.advance(Duration.ofMinutes(3));
        RemoteExecSandboxExecutor b2 = node("B", config);
        assertEquals("kept", b2.execute(chat, "cat k.txt", T).stdout().strip());
        assertEquals("B", store.get(chat).orElseThrow().nodeId());
    }
}
