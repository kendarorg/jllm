package org.kendar.llm.dockerjs;

import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.sandbox.ContainerExec;
import org.kendar.llm.harness.sandbox.DockerCommandRunner;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/** The process channel (bounded lines) and the docker launcher (exact argv), with fake processes. */
class TransportTest {

    @Test
    void channelCutsLinesIgnoresBlanksAndReportsEof() throws Exception {
        FakeProcess p = new FakeProcess();
        ProcessChannel ch = new ProcessChannel(p, 1024, () -> { });
        p.stdoutWriter.write("{\"a\":1}\n\n{\"b\":2}\n".getBytes(StandardCharsets.UTF_8));
        p.stdoutWriter.close();
        assertEquals("{\"a\":1}", ch.read(2000).line());
        assertEquals("{\"b\":2}", ch.read(2000).line());
        assertEquals(RunnerChannel.Kind.EOF, ch.read(2000).kind());
        ch.close();
    }

    @Test
    void lineOverTheCapIsNeverBufferedWhole() throws Exception {
        FakeProcess p = new FakeProcess();
        ProcessChannel ch = new ProcessChannel(p, 1024, () -> { });
        Thread w = Thread.ofPlatform().daemon().start(() -> {
            try {
                byte[] chunk = new byte[8192];
                java.util.Arrays.fill(chunk, (byte) 'x');
                for (int i = 0; i < 1000; i++) p.stdoutWriter.write(chunk); // 8 MB without a line break
            } catch (IOException e) {
                // the reader stopped: that is the point
            }
        });
        assertEquals(RunnerChannel.Kind.OVERSIZED, ch.read(5000).kind());
        ch.close();
        w.join(5000);
    }

    @Test
    void lineOfExactlyTheCapIsAccepted() throws Exception {
        FakeProcess p = new FakeProcess();
        ProcessChannel ch = new ProcessChannel(p, 100, () -> { });
        p.stdoutWriter.write(("y".repeat(100) + "\n").getBytes(StandardCharsets.UTF_8));
        assertEquals(100, ch.read(2000).line().length());
        ch.close();
    }

    @Test
    void sendWritesLinesAndCloseKillsTheProcess() throws Exception {
        FakeProcess p = new FakeProcess();
        boolean[] released = {false};
        ProcessChannel ch = new ProcessChannel(p, 1024, () -> released[0] = true);
        ch.send("{\"x\":1}");
        for (int i = 0; i < 100 && p.stdin.size() == 0; i++) Thread.sleep(20);
        assertEquals("{\"x\":1}\n", p.stdin.toString(StandardCharsets.UTF_8));
        ch.close();
        assertTrue(p.destroyed);
        assertTrue(released[0]);
        assertThrows(IOException.class, () -> ch.send("{}"));
    }

    // ── launcher ─────────────────────────────────────────────────────────────

    private static final class FakeContainers implements ContainerExec {
        final List<String> started = new ArrayList<>();
        final List<String> ran = new ArrayList<>();
        final List<String> images = new ArrayList<>();
        IOException runFails;
        int exit;
        boolean restarted;
        boolean closed;

        @Override
        public Exec start(String chatId, String image, String user, List<String> command) throws IOException {
            images.add("start:" + image);
            started.add(chatId + "|" + user + "|" + String.join(" ", command));
            FakeProcess p = new FakeProcess();
            return new Exec() {
                @Override
                public Process process() {
                    return p;
                }

                @Override
                public void close() {
                    closed = true;
                    p.destroy();
                }
            };
        }

        @Override
        public DockerCommandRunner.Result run(String chatId, String image, String user, List<String> command, Duration timeout) throws IOException {
            images.add("run:" + image);
            if (runFails != null) throw runFails;
            ran.add(user + "|" + String.join(" ", command));
            return new DockerCommandRunner.Result("", "", exit, false);
        }

        @Override
        public void restart(String chatId, String image) {
            images.add("restart:" + image);
            restarted = true;
        }
    }

    @Test
    void launcherStartsTheRunnerAsTheRunnerUserAndKillsByRunId() throws Exception {
        FakeContainers c = new FakeContainers();
        DockerRunnerLauncher l = new DockerRunnerLauncher(() -> Optional.of(c), () -> null);
        RunnerChannel ch = l.open("chat-9", "r-abc", 1024);
        assertEquals(List.of("chat-9|jsrunner|/opt/jllm/jsrunner/jsrun"), c.started);
        ch.close();
        assertTrue(c.closed, "closing the channel releases the container");

        assertTrue(l.kill("chat-9", "r-abc", Duration.ofSeconds(1)));
        assertEquals(List.of("jsrunner|/opt/jllm/jsrunner/jskill r-abc"), c.ran);
        c.exit = 1;
        assertFalse(l.kill("chat-9", "r-abc", Duration.ofSeconds(1)));
        l.restartContainer("chat-9", "r-abc");
        assertTrue(c.restarted);
    }

    @Test
    void launcherWithoutContainerAccessOrChatFailsClosed() {
        DockerRunnerLauncher none = new DockerRunnerLauncher(Optional::empty, () -> null);
        assertThrows(IOException.class, () -> none.open("chat", "r", 1024));
        assertFalse(none.kill("chat", "r", Duration.ofMillis(10)));
        DockerRunnerLauncher l = new DockerRunnerLauncher(() -> Optional.of(new FakeContainers()), () -> null);
        assertThrows(IOException.class, () -> l.open(null, "r", 1024));
    }

    // ── dedicated image ──────────────────────────────────────────────────────

    @Test
    void withoutAnImageEverythingRunsInTheChatsContainer() throws Exception {
        FakeContainers c = new FakeContainers();
        DockerRunnerLauncher l = new DockerRunnerLauncher(() -> Optional.of(c), () -> "  ");
        l.open("chat-1", "r-1", 1024).close();
        l.kill("chat-1", "r-1", Duration.ofSeconds(1));
        l.restartContainer("chat-1", "r-1");
        assertEquals(List.of("start:null", "run:null", "restart:null"), c.images);
    }

    @Test
    void withAnImageTheDedicatedContainerIsCheckedOnceThenUsed() throws Exception {
        FakeContainers c = new FakeContainers();
        DockerRunnerLauncher l = new DockerRunnerLauncher(() -> Optional.of(c), () -> " js:1 ");
        l.open("chat-1", "r-1", 1024).close();
        l.open("chat-1", "r-2", 1024).close();
        l.kill("chat-1", "r-2", Duration.ofSeconds(1));
        l.restartContainer("chat-1", "r-1");
        assertEquals(List.of("run:js:1", "start:js:1", "start:js:1", "run:js:1", "restart:js:1"), c.images);
        assertEquals("jsrunner|sh -c test -x /opt/jllm/jsrunner/jsrun && test -x /opt/jllm/jsrunner/jskill", c.ran.get(0));
    }

    @Test
    void aKillReachesTheContainerTheRunStartedInWhenTheImageChangesMeanwhile() throws Exception {
        FakeContainers c = new FakeContainers();
        String[] image = {null};
        DockerRunnerLauncher l = new DockerRunnerLauncher(() -> Optional.of(c), () -> image[0]);
        RunnerChannel inChat = l.open("chat-1", "r-1", 1024);
        image[0] = "js:1";
        RunnerChannel inOne = l.open("chat-1", "r-2", 1024);
        image[0] = "js:2";
        c.images.clear();
        l.kill("chat-1", "r-1", Duration.ofSeconds(1));
        l.restartContainer("chat-1", "r-1");
        l.kill("chat-1", "r-2", Duration.ofSeconds(1));
        l.restartContainer("chat-1", "r-2");
        assertEquals(List.of("run:null", "restart:null", "run:js:1", "restart:js:1"), c.images);
        inChat.close();
        inOne.close();
    }

    @Test
    void anImageWithoutTheRunnerProgramsFailsClosedAndIsCheckedAgain() {
        FakeContainers c = new FakeContainers();
        c.exit = 1;
        DockerRunnerLauncher l = new DockerRunnerLauncher(() -> Optional.of(c), () -> "plain:1");
        IOException e = assertThrows(IOException.class, () -> l.open("chat-1", "r-1", 1024));
        assertTrue(e.getMessage().contains("plain:1") && e.getMessage().contains("/opt/jllm/jsrunner/jsrun"), e.getMessage());
        assertEquals(List.of("run:plain:1"), c.images, "nothing was started, in the dedicated container or the chat's");
        c.exit = 0;
        assertDoesNotThrow(() -> l.open("chat-1", "r-2", 1024).close());
    }

    @Test
    void anImageThatCannotBeStartedFailsClosedWithoutTouchingTheChatsContainer() {
        FakeContainers c = new FakeContainers();
        c.runFails = new IOException("pull access denied for nope");
        DockerRunnerLauncher l = new DockerRunnerLauncher(() -> Optional.of(c), () -> "nope:1");
        IOException e = assertThrows(IOException.class, () -> l.open("chat-1", "r-1", 1024));
        assertTrue(e.getMessage().contains("nope:1") && e.getMessage().contains("pull access denied"), e.getMessage());
        assertEquals(List.of("run:nope:1"), c.images);
    }

    @Test
    void anInvalidImageSettingFailsClosed() {
        FakeContainers c = new FakeContainers();
        DockerRunnerLauncher l = new DockerRunnerLauncher(() -> Optional.of(c), () -> {
            throw new IllegalStateException("bad image setting");
        });
        IOException e = assertThrows(IOException.class, () -> l.open("chat-1", "r-1", 1024));
        assertTrue(e.getMessage().contains("bad image setting"));
        assertTrue(c.images.isEmpty());
        assertFalse(l.kill("chat-1", "r-1", Duration.ofMillis(10)));
    }
}
