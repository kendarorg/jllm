package org.kendar.llm.harness.sandbox;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.HarnessConfig;
import org.kendar.llm.harness.sandbox.RemoteExecSandboxExecutorTest.FakeDocker;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** The dedicated container of {@link ContainerExec} (script image): identity, hardening and isolation from the backups. */
class DedicatedContainerTest {

    @TempDir
    Path tmp;
    FakeDocker docker;

    @BeforeEach
    void setUp() throws Exception {
        Assumptions.assumeTrue(TestPython.available(), "python needed (python, python3 or py)");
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

    private RemoteExecSandboxExecutor web(String scope) {
        HarnessConfig config = HarnessConfig.defaults().withDockerProfile("hardened").withDockerScope(scope);
        return new RemoteExecSandboxExecutor(config, docker, null, new ChatDirLayout(tmp.resolve("web")),
                RemoteExecSandboxExecutor.Kind.WEB, tmp.resolve("web"), chat -> "u1", null, null, null);
    }

    @Test
    void dedicatedContainerIsCreatedFromItsImageWithTheHardenedProfileAndItsOwnName() throws Exception {
        var box = web("chat");
        try {
            try {
                box.run("chat-1", "js:1", "jsrunner", List.of("true"), Duration.ofSeconds(30));
            } catch (java.io.IOException ignored) {
                // the fake answers the exec with a plain failure: only the creation matters here
            }
            List<String> create = docker.first("create");
            assertTrue(create.contains("jllm-web-chat-1-js"), create.toString());
            assertTrue(create.contains("js:1"), "started from the script image: " + create);
            assertFalse(create.contains(HarnessConfig.Docker.DEFAULT_IMAGE), create.toString());
            assertTrue(create.contains("--network") && create.contains("none"), create.toString());
            assertTrue(create.contains("--read-only") && create.contains("--cap-drop"), create.toString());
            assertTrue(create.contains("jllm.slot=js") && create.contains("jllm.owner=chat-1"), create.toString());
            assertTrue(create.contains("--memory"), "same limits as the sandbox container");
            assertNull(box.containerOf("chat-1"), "the chat's own container was not started");
        } finally {
            box.close();
        }
    }
}
