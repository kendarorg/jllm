package org.kendar.llm.harness.sandbox;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.HarnessConfig;
import org.kendar.llm.harness.sandbox.RemoteExecSandboxExecutorTest.FakeDocker;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The scope change of a user (per chat to per user and back): the workspace is kept and moved into the new layout, the
 * old containers are dropped, a failed migration keeps its backup, an over-quota workspace is flagged, running commands
 * are stopped; and parallel chats of one user in {@code user} scope. Against the real daemon behind a fake docker CLI.
 */
class ScopeMigrationTest {

    private static final Duration T = Duration.ofSeconds(30);

    @TempDir
    Path tmp;
    FakeDocker docker;
    final AtomicReference<String> scope = new AtomicReference<>("chat");
    final AtomicReference<HarnessConfig.Cleanup> cleanup = new AtomicReference<>();
    final List<String> warnings = new ArrayList<>();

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

    private RemoteExecSandboxExecutor box(BigFilesStorage files) throws IOException {
        Path base = Files.createDirectories(tmp.resolve("web"));
        return new RemoteExecSandboxExecutor(HarnessConfig.defaults(), docker, null, new ChatDirLayout(base),
                RemoteExecSandboxExecutor.Kind.WEB, base, c -> "alice",
                c -> new SandboxPolicy(null, scope.get(), null, null, null, null, null, cleanup.get(), null), null, files)
                .onWarning(warnings::add);
    }

    /** What the new container would find empty: the workspace of the old one is gone. */
    private void wipeWorkspace() throws IOException {
        try (Stream<Path> s = Files.list(tmp.resolve("ws"))) {
            for (Path p : s.toList()) {
                try (Stream<Path> w = Files.walk(p)) {
                    for (Path f : w.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(f);
                }
            }
        }
    }

    private static Set<String> names(InputStream zip) throws IOException {
        Set<String> out = new HashSet<>();
        try (ZipInputStream in = new ZipInputStream(zip)) {
            for (ZipEntry e; (e = in.getNextEntry()) != null; ) out.add(e.getName());
        }
        return out;
    }

    @Test
    void chatToUserKeepsTheWorkspaceInTheChatDirectoryAndDropsTheOldContainers() throws Exception {
        RemoteExecSandboxExecutor box = box(null);
        assertEquals(0, box.execute("chat-1", "echo kept > keep.txt && mkdir d && echo deep > d/x.txt", T).exitCode());
        long removed = docker.count("rm");

        var m = box.migrateScope("alice", List.of("chat-1"), "chat", "user");
        assertTrue(m.ok(), m.toString());
        assertEquals(List.of("chat/chat-1"), m.migrated());
        assertEquals(removed + 1, docker.count("rm"), "the old container is dropped");
        assertTrue(box.backupInfo("chat/chat-1").isEmpty(), "the chat-layout backup is gone");
        var info = box.backupInfo("user/alice").orElseThrow();
        assertEquals("alice", info.userId());
        try (InputStream z = box.openBackup("user/alice")) {
            Set<String> n = names(z);
            assertTrue(n.contains("chat-1/keep.txt") && n.contains("chat-1/d/x.txt"), n.toString());
        }

        // the next use in user scope starts a fresh container that restores the workspace under /workspace/<chatId>
        wipeWorkspace();
        scope.set("user");
        assertEquals("kept", box.execute("chat-1", "cat keep.txt", T).stdout().strip());
        assertEquals("deep", Files.readString(tmp.resolve("ws/chat-1/d/x.txt")).strip());
        assertTrue(String.join(" ", docker.last("create")).contains("jllm-web-user-alice"));
    }

    @Test
    void userToChatGivesEachChatItsOwnDirectoryAsTheWholeWorkspace() throws Exception {
        scope.set("user");
        RemoteExecSandboxExecutor box = box(null);
        box.execute("chat-1", "echo one > f.txt", T);
        box.execute("chat-2", "echo two > f.txt", T);
        box.execute("chat-1", "echo shared > ../shared.txt", T); // outside any chat directory: not part of a workspace

        var m = box.migrateScope("alice", List.of("chat-1", "chat-2", "chat-3"), "user", "chat");
        assertTrue(m.ok(), m.toString());
        assertEquals(List.of("user/alice"), m.migrated());
        assertTrue(box.backupInfo("user/alice").isEmpty());
        assertTrue(docker.calls.stream().anyMatch(c -> c.size() > 3 && c.get(1).equals("volume") && c.get(2).equals("rm")
                && c.get(c.size() - 1).equals("jllm-alice")), "the user's volume is dropped");
        try (InputStream z = box.openBackup("chat/chat-1")) {
            Set<String> n = names(z);
            assertTrue(n.contains("f.txt") && !n.contains("chat-1/f.txt") && !n.contains("shared.txt"), n.toString());
        }
        try (InputStream z = box.openBackup("chat/chat-2")) {
            assertTrue(names(z).contains("f.txt"));
        }
        assertTrue(box.backupInfo("chat/chat-3").isEmpty(), "a chat without files has no backup");

        wipeWorkspace();
        scope.set("chat");
        assertEquals("one", box.execute("chat-1", "cat f.txt", T).stdout().strip());
    }

    @Test
    void aFailedMigrationKeepsTheContainerAndItsBackupForARetry() throws Exception {
        LocalBigFilesStorage real = new LocalBigFilesStorage(tmp.resolve("store"));
        AtomicReference<Boolean> failUser = new AtomicReference<>(true);
        BigFilesStorage flaky = new BigFilesStorage() {
            public long put(String key, InputStream in) throws IOException {
                if (key.startsWith("user/") && failUser.get()) throw new IOException("storage is down");
                return real.put(key, in);
            }

            public InputStream open(String key) throws IOException {
                return real.open(key);
            }

            public boolean exists(String key) {
                return real.exists(key);
            }

            public long size(String key) throws IOException {
                return real.size(key);
            }

            public boolean delete(String key) throws IOException {
                return real.delete(key);
            }
        };
        RemoteExecSandboxExecutor box = box(flaky);
        box.execute("chat-1", "echo kept > keep.txt", T);
        long removed = docker.count("rm");

        var m = box.migrateScope("alice", List.of("chat-1"), "chat", "user");
        assertFalse(m.ok());
        assertTrue(m.migrated().isEmpty());
        assertTrue(m.failed().get(0).contains("storage is down"), m.toString());
        assertEquals(removed, docker.count("rm"), "the old container is not dropped");
        assertTrue(box.backupInfo("chat/chat-1").isPresent(), "its backup stays");
        assertTrue(box.backupInfo("user/alice").isEmpty());
        assertEquals("kept", box.execute("chat-1", "cat keep.txt", T).stdout().strip(), "the workspace still works");

        failUser.set(false); // retry
        assertTrue(box.migrateScope("alice", List.of("chat-1"), "chat", "user").ok());
        assertTrue(box.backupInfo("user/alice").isPresent());
    }

    @Test
    void aWorkspaceOverTheQuotaOfTheNewScopeIsMigratedAnywayAndFlagged() throws Exception {
        cleanup.set(new HarnessConfig.Cleanup(0, "stop", 0, 10, 0)); // 10 bytes
        RemoteExecSandboxExecutor box = box(null);
        box.execute("chat-1", "head -c 5000 /dev/zero | tr '\\0' x > big.txt", T);
        var m = box.migrateScope("alice", List.of("chat-1"), "chat", "user");
        assertTrue(m.ok(), m.toString());
        assertEquals(List.of("user/alice"), m.overQuota());
        assertTrue(box.backupInfo("user/alice").isPresent());
        assertTrue(warnings.stream().anyMatch(w -> w.contains("over the limit")), warnings.toString());
        scope.set("user"); // the container of the new scope
        // writes of the flagged workspace are blocked through the file tools until it is under the quota
        assertThrows(IllegalArgumentException.class, () -> box.files("chat-1", "main")
                .writeTarget("new.txt", false));
        assertDoesNotThrow(() -> box.files("chat-1", "main").writeTarget("new.txt", true), "the scratch dir stays writable");
    }

    @Test
    void migrationStopsTheRunningCommandsBeforeTheBackup() throws Exception {
        RemoteExecSandboxExecutor box = box(null);
        box.execute("chat-1", "echo kept > keep.txt", T);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<ExecutionResult> running = pool.submit(() -> box.execute("chat-1", "sleep 60", Duration.ofSeconds(120)));
            long end = System.currentTimeMillis() + 10_000;
            while (!box.registryBusy("chat-1") && System.currentTimeMillis() < end) Thread.sleep(20);
            assertTrue(box.registryBusy("chat-1"));
            var m = box.migrateScope("alice", List.of("chat-1"), "chat", "user");
            assertTrue(m.ok(), m.toString());
            ExecutionResult r = running.get(20, java.util.concurrent.TimeUnit.SECONDS);
            assertNotEquals(0, r.exitCode(), "the command did not run to its end");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void parallelChatsOfOneUserShareTheContainerAndKeepTheirOwnDirectories() throws Exception {
        scope.set("user");
        RemoteExecSandboxExecutor box = box(null);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<ExecutionResult>> all = new ArrayList<>();
            for (int i = 1; i <= 4; i++) {
                String chat = "chat-" + i;
                all.add(pool.submit(() -> box.execute(chat, "sleep 1; echo " + chat + " > own.txt; pwd", T)));
            }
            for (int i = 0; i < 4; i++) {
                ExecutionResult r = all.get(i).get(60, java.util.concurrent.TimeUnit.SECONDS);
                assertEquals(0, r.exitCode(), r.stderr());
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, docker.count("create"), "one container for the user, however many chats start together");
        for (int i = 1; i <= 4; i++) {
            assertEquals("chat-" + i, Files.readString(tmp.resolve("ws/chat-" + i + "/own.txt")).strip());
        }
    }

    @Test
    void archiveHelpersMoveEntriesUnderAPrefixAndBack() throws Exception {
        Path dir = Files.createDirectories(tmp.resolve("src"));
        Files.createDirectories(dir.resolve("d"));
        Files.writeString(dir.resolve("a.txt"), "a");
        Files.writeString(dir.resolve("d/b.txt"), "b");
        byte[] zip = WorkspaceArchive.pack(dir);
        byte[] under = WorkspaceArchive.prefixed(zip, "chat-9/");
        Path out = Files.createDirectories(tmp.resolve("out"));
        WorkspaceArchive.unpack(under, out);
        assertEquals("a", Files.readString(out.resolve("chat-9/a.txt")));
        assertEquals("b", Files.readString(out.resolve("chat-9/d/b.txt")));
        byte[] back = WorkspaceArchive.subtree(under, "chat-9/");
        Path out2 = Files.createDirectories(tmp.resolve("out2"));
        WorkspaceArchive.unpack(back, out2);
        assertEquals("a", Files.readString(out2.resolve("a.txt")));
        assertNull(WorkspaceArchive.subtree(under, "chat-1/"));
        // merge: the second wins, both survive
        Path dir2 = Files.createDirectories(tmp.resolve("src2"));
        Files.writeString(dir2.resolve("a.txt"), "A2");
        Files.writeString(dir2.resolve("c.txt"), "c");
        byte[] merged = WorkspaceArchive.merge(zip, WorkspaceArchive.pack(dir2));
        Path out3 = Files.createDirectories(tmp.resolve("out3"));
        WorkspaceArchive.unpack(merged, out3);
        assertEquals("A2", Files.readString(out3.resolve("a.txt")));
        assertEquals("b", Files.readString(out3.resolve("d/b.txt")));
        assertEquals("c", Files.readString(out3.resolve("c.txt")));
        assertThrows(IllegalArgumentException.class, () -> WorkspaceArchive.prefixed(zip, "../x/"));
    }
}
