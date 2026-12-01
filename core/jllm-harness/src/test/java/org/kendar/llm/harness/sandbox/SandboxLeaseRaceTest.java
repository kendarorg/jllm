package org.kendar.llm.harness.sandbox;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.HarnessConfig;
import org.kendar.llm.harness.sandbox.RemoteExecSandboxExecutorTest.FakeDocker;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Two nodes (executors) sharing one lease store and one docker: create race, shared last use, lease expiry. */
class SandboxLeaseRaceTest {

    private static final Duration T = Duration.ofSeconds(30);

    @TempDir
    Path tmp;
    FakeDocker docker;
    final SandboxLeaseStore store = new InMemorySandboxLeaseStore();

    @BeforeEach
    void setUp() throws Exception {
        Assumptions.assumeTrue(has("python", "--version") || has("python3", "--version"), "python needed");
        Assumptions.assumeTrue(has("sh", "-c", "true"), "sh needed");
        System.setProperty("jllm.home", tmp.resolve("home").toString());
        docker = new FakeDocker(tmp.resolve("ws"));
    }

    @AfterEach
    void tearDown() {
        if (docker != null) docker.stopDaemon();
        System.clearProperty("jllm.home");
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

    private RemoteExecSandboxExecutor node(String id) throws Exception {
        HarnessConfig config = HarnessConfig.defaults().withDocker(new SandboxPolicy(null, null, null, null, null, null,
                null, new HarnessConfig.Cleanup(5, "stop", 0, 0, 0), null).over(HarnessConfig.defaults().sandbox().docker()));
        Path base = Files.createDirectories(tmp.resolve("web"));
        return new RemoteExecSandboxExecutor(config, docker, null, new ChatDirLayout(base),
                RemoteExecSandboxExecutor.Kind.WEB, base, null, null, null, null).shareRegistry(store, id);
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
    void anotherNodesTouchKeepsTheContainerAndTheSweepWaitsForLeaseExpiry() throws Exception {
        RemoteExecSandboxExecutor a = node("A");
        RemoteExecSandboxExecutor b = node("B");
        a.execute("chat-1", "true", T);
        b.execute("chat-1", "true", T);
        assertEquals(1, docker.count("create"), "B serves the container of A");
        assertEquals("A", store.get("chat-1").orElseThrow().nodeId(), "A keeps the lease");
        long now = System.currentTimeMillis();
        store.touch("chat-1", now + 4 * 60_000); // B used it recently
        assertTrue(a.sweep(now + 6 * 60_000).isEmpty(), "shared last use is recent");
        assertEquals(List.of("stopped jllm-web-chat-1"), a.sweep(now + 10 * 60_000));
        assertTrue(store.get("chat-1").isEmpty(), "reaping releases the row");
    }

    @Test
    void aNodeOnlyReapsWhenTheLeaseIsFreeExpiredOrItsOwn() throws Exception {
        RemoteExecSandboxExecutor a = node("A");
        RemoteExecSandboxExecutor b = node("B");
        a.execute("chat-1", "true", T);
        b.execute("chat-1", "true", T);
        long now = System.currentTimeMillis();
        long later = now + 10 * 60_000;
        assertTrue(store.tryAcquire("chat-1", "jllm-web-chat-1", "default", "A", later, ContainerRegistry.LEASE_MILLIS));
        assertTrue(b.sweep(later + 60_000).isEmpty(), "A holds a live lease");
        assertEquals(List.of("stopped jllm-web-chat-1"), b.sweep(later + 3 * 60_000), "lease expired");
    }
}
