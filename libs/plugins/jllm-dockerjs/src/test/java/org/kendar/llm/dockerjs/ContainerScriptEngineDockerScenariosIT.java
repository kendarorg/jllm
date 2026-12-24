package org.kendar.llm.dockerjs;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.sandbox.DockerCommandRunner;
import org.kendar.llm.harness.testsupport.HarnessTestSupport;
import org.kendar.llm.harness.testsupport.docker.RequiresDocker;
import org.kendar.llm.harness.tools.HarnessTool;
import org.kendar.llm.harness.tools.ToolKind;
import org.kendar.llm.js.JsResult;
import org.kendar.llm.js.StandardScriptPolicy;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real Docker, containers made by the sandbox registry (hardened profile: {@code --network none}, exec tunnel), the
 * runner of docker/sandbox: daemon restart in the middle of a run, no network, and a per-user container shared by
 * two chats. Skipped without a Docker daemon; the image is built when missing ({@link DockerJsImage}); not part of the default surefire
 * run (name ends in IT).
 */
@RequiresDocker
class ContainerScriptEngineDockerScenariosIT {

    @TempDir
    Path tmp;

    private static List<HarnessTool> tools(String... fileTools) {
        List<HarnessTool> l = new ArrayList<>(RealSandbox.fileToolDefinitions(fileTools));
        l.add(HarnessTestSupport.tool("gate", "G", ToolKind.READ_ONLY, (c, i) -> ""));
        return l;
    }

    @Test
    void containerRestartedMidRunEndsTheRunClearlyAndTheNextRunWorks() throws Exception {
        try (RealSandbox sb = new RealSandbox(tmp, "user", null, () -> null)) {
            CountDownLatch wrote = new CountDownLatch(1);
            java.util.concurrent.atomic.AtomicInteger writes = new java.util.concurrent.atomic.AtomicInteger();
            // the write call is counted by Fixtures.Run; the loop after it is what the restart interrupts
            Fixtures.Run counted = new Fixtures.Run(Set.of("write_file", "gate"), 20, (t, a) -> {
                if (t.equals("gate")) {
                    wrote.countDown();
                    return "";
                }
                writes.incrementAndGet();
                return sb.fileTools("chat-1", Map.of()).invoke(t, a);
            });
            CompletableFuture<JsResult> first = CompletableFuture.supplyAsync(() -> sb.engine.run(counted.request(
                    "tools.write_file({path: 'once.txt', content: 'x', append: true}); tools.gate({}); while (true) {}",
                    50, tools("write_file"))));
            assertTrue(wrote.await(60, TimeUnit.SECONDS), "the script did not reach its loop");
            String name = sb.containers().get(0);
            assertNotNull(sb.docker("restart", "-t", "1", name), "docker restart failed");
            JsResult r = assertTimeoutPreemptively(Duration.ofSeconds(90), () -> first.get());
            assertFalse(r.ok(), r.toString());
            assertNotNull(r.error());
            assertFalse(r.error().isBlank());
            assertEquals(1, writes.get(), "the write call ran more than once");
            assertEquals("x", read(sb, "chat-1", "once.txt"), "the append was applied exactly once");

            // the container is back: the next run_js works
            Fixtures.Run again = new Fixtures.Run(Set.of("gate"), 5, (t, a) -> "gate-ok");
            JsResult ok = assertTimeoutPreemptively(Duration.ofSeconds(90), () -> sb.engine.run(
                    again.request("return tools.gate({});", 30, tools())));
            assertTrue(ok.ok(), ok.toString());
            assertEquals(1, again.executed.get());
        }
    }

    private static String read(RealSandbox sb, String chat, String path) throws Exception {
        var files = sb.box.files(chat, "main");
        byte[] b = files.read(files.readTarget(path), 0, -1);
        return new String(b, java.nio.charset.StandardCharsets.UTF_8);
    }

    @Test
    void noNetworkContainerRunsThroughTheExecTunnelAndTheScriptHasNoWayOut() throws Exception {
        try (RealSandbox sb = new RealSandbox(tmp, "user", null, () -> null)) {
            Fixtures.Run run = new Fixtures.Run(Set.of("gate"), 5, (t, a) -> "tunnel-ok");
            JsResult r = sb.engine.run(run.request(
                    "return JSON.stringify({gate: tools.gate({}), fetch: typeof fetch, xhr: typeof XMLHttpRequest, "
                            + "java: typeof Java, ws: typeof WebSocket, req: typeof require});", 30, tools()));
            assertTrue(r.ok(), r.toString());
            assertEquals(1, run.executed.get());
            assertTrue(r.value().contains("tunnel-ok"), r.value());
            for (String g : List.of("fetch", "xhr", "java", "ws", "req")) {
                assertTrue(r.value().replace("\\", "").contains("\"" + g + "\":\"undefined\""), r.value());
            }

            String name = sb.containers().get(0);
            assertEquals("none", sb.docker("inspect", "-f", "{{.HostConfig.NetworkMode}}", name).strip());
            // and the container itself cannot reach out (what a script escaping its runner would face)
            DockerCommandRunner.Result net = sb.box.run("chat-1", null, "jsrunner", List.of("python", "-c",
                    "import socket,sys\ntry:\n s=socket.create_connection(('1.1.1.1',53),3)\n print('REACHED')\n"
                            + "except OSError:\n print('NO-NETWORK')\n"), Duration.ofSeconds(30));
            assertTrue(net.stdout().contains("NO-NETWORK"), net.stdout() + net.stderr());
        }
    }

    @Test
    void perUserContainerKeepsRunsAndChatRootsApart() throws Exception {
        try (RealSandbox sb = new RealSandbox(tmp, "user", null, () -> null)) {
            CountDownLatch bothIn = new CountDownLatch(2);
            CountDownLatch release = new CountDownLatch(1);
            StandardScriptPolicy.ToolInvoker gate = (t, a) -> {
                bothIn.countDown();
                try {
                    release.await(60, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return "";
            };
            Set<String> allowed = Set.of("write_file", "read_file", "gate");
            Fixtures.Run a = new Fixtures.Run(allowed, 20, sb.fileTools("chatA", Map.of("gate", gate)));
            Fixtures.Run b = new Fixtures.Run(allowed, 20, sb.fileTools("chatB", Map.of("gate", gate)));
            CompletableFuture<JsResult> ra = CompletableFuture.supplyAsync(() -> sb.engine.run(request(a, "chatA",
                    "tools.write_file({path: 'secret.txt', content: 'secret-of-A'}); tools.gate({}); "
                            + "return tools.read_file({path: 'secret.txt'});")));
            CompletableFuture<JsResult> rb = CompletableFuture.supplyAsync(() -> sb.engine.run(request(b, "chatB",
                    "tools.write_file({path: 'mine.txt', content: 'secret-of-B'}); tools.gate({}); return 'b-done';")));
            assertTrue(bothIn.await(90, TimeUnit.SECONDS), "both scripts must be in the container at once");

            // one container for the user, one run directory per run, each named by its own run id
            assertEquals(1, sb.containers().size(), sb.containers().toString());
            DockerCommandRunner.Result ls = sb.box.run("chatA", null, "jsrunner",
                    List.of("sh", "-c", "ls -1 /tmp/jllm-js"), Duration.ofSeconds(30));
            List<String> dirs = ls.stdout().lines().map(String::strip).filter(s -> !s.isEmpty()).toList();
            assertEquals(2, dirs.size(), ls.stdout() + ls.stderr());
            assertEquals(2, new HashSet<>(dirs).size());
            for (String d : dirs) assertTrue(d.startsWith("r-"), d);
            release.countDown();
            JsResult resA = ra.get(90, TimeUnit.SECONDS), resB = rb.get(90, TimeUnit.SECONDS);
            assertTrue(resA.ok(), resA.toString());
            assertTrue(resB.ok(), resB.toString());
            assertTrue(resA.value().contains("secret-of-A"), resA.value());
            DockerCommandRunner.Result left = sb.box.run("chatA", null, "jsrunner",
                    List.of("sh", "-c", "ls -1 /tmp/jllm-js | wc -l"), Duration.ofSeconds(30));
            assertEquals("0", left.stdout().strip(), "run directories are removed with their run");

            // the chats' roots: files of the same user container, one directory per chat
            assertEquals("secret-of-A", read(sb, "chatA", "secret.txt"));
            assertEquals("secret-of-B", read(sb, "chatB", "mine.txt"));
            String[] attacks = {"secret.txt", "../chatA/secret.txt", "/workspace/chatA/secret.txt",
                    "/workspace/../workspace/chatA/secret.txt"};
            for (String path : attacks) {
                Fixtures.Run probe = new Fixtures.Run(Set.of("read_file"), 5, sb.fileTools("chatB", Map.of()));
                JsResult r = sb.engine.run(request(probe, "chatB",
                        "try { return 'LEAK:' + tools.read_file({path: " + quote(path) + "}); } "
                                + "catch (e) { return 'BLOCKED:' + e; }"));
                assertTrue(r.ok(), r.toString());
                assertFalse(r.value().contains("secret-of-A"), path + " leaked: " + r.value());
                assertTrue(r.value().contains("BLOCKED:"), path + " -> " + r.value());
            }
            assertNotEquals(sb.box.workDir("chatA"), sb.box.workDir("chatB"));
        }
    }

    private static String quote(String s) {
        return "'" + s.replace("\\", "\\\\").replace("'", "\\'") + "'";
    }

    private static org.kendar.llm.js.ScriptRequest request(Fixtures.Run run, String chat, String code) {
        return new org.kendar.llm.js.ScriptRequest("run", chat, code, 30, tools("write_file", "read_file"), run.policy,
                null, null, null);
    }

    // ── dedicated script image ───────────────────────────────────────────────

    /** An image that has python (so the sandbox daemon starts) but none of the runner programs. */
    private static final String PLAIN_IMAGE = "python:3.12-slim";

    private static void requireLocal(String image) {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                RealSandbox.hasImage(image), "image " + image + " is not on the daemon");
    }

    @Test
    void dedicatedImageRunsScriptsInItsOwnHardenedContainerAndFileToolsStayInTheChat() throws Exception {
        requireLocal(PLAIN_IMAGE);
        String scriptImage = DockerJsImage.ensure();
        // the sandbox container has no runner: only a dedicated container can run the script
        try (RealSandbox sb = new RealSandbox(tmp, "user", PLAIN_IMAGE, () -> scriptImage)) {
            Fixtures.Run run = new Fixtures.Run(Set.of("write_file", "read_file"), 20, sb.fileTools("chat-1", Map.of()));
            JsResult r = sb.engine.run(run.request(
                    "tools.write_file({path: 'from-script.txt', content: 'hello'}); return tools.read_file({path: 'from-script.txt'});",
                    30, tools("write_file", "read_file")));
            assertTrue(r.ok(), r.toString());
            assertTrue(r.value().contains("hello"), r.value());
            assertEquals("hello", read(sb, "chat-1", "from-script.txt"), "the file tool wrote in the chat's own sandbox");

            List<String> names = sb.containers();
            assertEquals(2, names.size(), names.toString());
            String js = names.stream().filter(n -> n.endsWith("-js")).findFirst().orElseThrow();
            String plain = names.stream().filter(n -> !n.endsWith("-js")).findFirst().orElseThrow();
            assertEquals(scriptImage, sb.docker("inspect", "-f", "{{.Config.Image}}", js).strip());
            assertEquals(PLAIN_IMAGE, sb.docker("inspect", "-f", "{{.Config.Image}}", plain).strip());
            assertEquals("none", sb.docker("inspect", "-f", "{{.HostConfig.NetworkMode}}", js).strip());
            assertEquals("true", sb.docker("inspect", "-f", "{{.HostConfig.ReadonlyRootfs}}", js).strip());
            assertTrue(sb.docker("inspect", "-f", "{{.HostConfig.CapDrop}}", js).toUpperCase().contains("ALL"));
            assertTrue(sb.docker("inspect", "-f", "{{.HostConfig.SecurityOpt}}", js).contains("no-new-privileges"));
            // the dedicated container never got the chat's files
            assertEquals("0", sb.docker("exec", js, "sh", "-c", "ls -A /workspace | wc -l").strip());
            // and the sandbox container never ran a script
            assertEquals("0", sb.docker("exec", plain, "sh", "-c", "ls /tmp/jllm-js 2>/dev/null | wc -l").strip());
        }
    }

    @Test
    void dedicatedImageWithoutTheRunnerFailsClosedAndNeverUsesTheSandboxContainer() throws Exception {
        requireLocal(PLAIN_IMAGE);
        try (RealSandbox sb = new RealSandbox(tmp, "user", null, () -> PLAIN_IMAGE)) {
            // the sandbox container (test image) has the runner, the dedicated one (plain python) does not
            Fixtures.Run run = new Fixtures.Run(Set.of("gate"), 5, (t, a) -> "ran");
            JsResult r = sb.engine.run(run.request("return tools.gate({});", 30, tools()));
            assertFalse(r.ok(), r.toString());
            assertTrue(r.error().contains(PLAIN_IMAGE) && r.error().contains("jsrun"), r.error());
            assertEquals(0, run.executed.get(), "no script ran");
        }
    }

    @Test
    void unavailableDedicatedImageFailsClosed() throws Exception {
        try (RealSandbox sb = new RealSandbox(tmp, "user", null, () -> "jllm-it-missing/none:0")) {
            Fixtures.Run run = new Fixtures.Run(Set.of("gate"), 5, (t, a) -> "ran");
            JsResult r = sb.engine.run(run.request("return tools.gate({});", 30, tools()));
            assertFalse(r.ok(), r.toString());
            assertTrue(r.error().contains("jllm-it-missing/none:0"), r.error());
            assertEquals(0, run.executed.get());
        }
    }

    @Test
    void changingTheDedicatedImageReplacesTheIdleContainer() throws Exception {
        requireLocal(PLAIN_IMAGE);
        String good = DockerJsImage.ensure();
        java.util.concurrent.atomic.AtomicReference<String> image = new java.util.concurrent.atomic.AtomicReference<>(good);
        try (RealSandbox sb = new RealSandbox(tmp, "user", null, image::get)) {
            Fixtures.Run run = new Fixtures.Run(Set.of("gate"), 5, (t, a) -> "ran");
            assertTrue(sb.engine.run(run.request("return tools.gate({});", 30, tools())).ok());
            image.set(PLAIN_IMAGE);
            JsResult r = sb.engine.run(run.request("return tools.gate({});", 30, tools()));
            assertFalse(r.ok(), "the new image has no runner: " + r);
            image.set(null);
            assertTrue(sb.engine.run(run.request("return tools.gate({});", 30, tools())).ok(),
                    "empty again: the sandbox container runs it");
        }
    }
}
