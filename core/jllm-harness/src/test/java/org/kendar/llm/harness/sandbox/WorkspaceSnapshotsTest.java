package org.kendar.llm.harness.sandbox;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.HarnessConfig;
import org.kendar.llm.harness.sandbox.RemoteExecSandboxExecutorTest.FakeDocker;
import org.kendar.llm.snapshot.SnapshotLink;
import org.kendar.llm.snapshot.Snapshots;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The workspaces of web containers in the snapshot store: backups and per-step snapshots go there, a new container
 * starts from the newest one, deleting a chat or expiring a record deletes them, and the steps are linked. Real
 * {@code sandbox-agent.py} behind a fake docker CLI.
 */
class WorkspaceSnapshotsTest {

    private static final Duration T = Duration.ofSeconds(30);

    @TempDir
    Path tmp;
    FakeDocker docker;
    final HarnessConfig config = HarnessConfig.defaults();
    RecordingSnapshotStore store;
    Snapshots snapshots;

    @BeforeEach
    void setUp() throws Exception {
        Assumptions.assumeTrue(TestPython.available(), "python needed (python, python3 or py)");
        Assumptions.assumeTrue(has("sh", "-c", "true"), "sh needed");
        System.setProperty("jllm.home", tmp.resolve("home").toString());
        docker = new FakeDocker(tmp.resolve("ws"));
        store = new RecordingSnapshotStore(tmp.resolve("snapshots"));
        snapshots = store.snapshots();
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

    private RemoteExecSandboxExecutor web(Path base) {
        return new RemoteExecSandboxExecutor(config, docker, null, new ChatDirLayout(base),
                RemoteExecSandboxExecutor.Kind.WEB, base, c -> "alice", null, null, snapshots);
    }

    /** The container is gone with its files (killed, its host lost): the next one finds an empty workspace. */
    private void killContainer() throws IOException {
        docker.stopDaemon();
        try (Stream<Path> s = Files.list(tmp.resolve("ws"))) {
            for (Path p : s.toList()) {
                try (Stream<Path> w = Files.walk(p)) {
                    for (Path f : w.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(f);
                }
            }
        }
    }

    @Test
    void theBackupIsASnapshotAndTheRecordNamesIt() throws Exception {
        Path base = Files.createDirectories(tmp.resolve("web"));
        RemoteExecSandboxExecutor box = web(base);
        box.execute("chat-1", "echo kept > keep.txt", T);
        box.close();
        var latest = store.latest("chat/chat-1").orElseThrow();
        BackupRecord rec = new FileBackupRecordStore(k -> base.resolve("chat-1/.jllm"), base).get("chat/chat-1").orElseThrow();
        assertEquals(latest.id(), rec.snapshot());
        assertFalse(Files.exists(base.resolve(".backups")), "no tarball on the node's disk");
        assertFalse(Files.exists(base.resolve(".snapshots")), "nothing in the default local store");
        assertEquals("backup", snapshots.links().ofChat("chat-1").get(0).reason());
    }

    @Test
    void killingTheContainerAndRestoringGivesTheWorkspaceAtTheLastStep() throws Exception {
        Path base = Files.createDirectories(tmp.resolve("web"));
        RemoteExecSandboxExecutor box = web(base);
        box.execute("chat-1", "echo one > f.txt", T);
        assertEquals(SnapshotOutcome.TAKEN, box.snapshot("chat-1", 3, "step"));
        box.execute("chat-1", "echo two > f.txt && echo new > g.txt", T);
        assertEquals(SnapshotOutcome.TAKEN, box.snapshot("chat-1", 5, "step"));
        killContainer(); // no backup: the node or the container died

        RemoteExecSandboxExecutor next = web(base); // another node, or this one restarted
        assertEquals("two", next.execute("chat-1", "cat f.txt", T).stdout().strip());
        assertEquals("new", next.execute("chat-1", "cat g.txt", T).stdout().strip());
        assertTrue(store.calls.contains("restore chat/chat-1"), store.calls.toString());

        List<SnapshotLink> links = snapshots.links().ofChat("chat-1");
        assertEquals(List.of(5L, 3L), links.stream().map(SnapshotLink::step).toList());
        assertTrue(links.stream().allMatch(l -> l.owner().equals("chat/chat-1") && l.backend().equals("local")
                && l.size() > 0 && l.durationMs() >= 0));
        assertEquals(2, store.list("chat/chat-1").size());
    }

    @Test
    void restoringAStepPutsTheWorkspaceBackAndRemovesWhatWasMadeSince() throws Exception {
        Path base = Files.createDirectories(tmp.resolve("web"));
        RemoteExecSandboxExecutor box = web(base);
        box.execute("chat-1", "echo one > f.txt", T);
        assertEquals(SnapshotOutcome.TAKEN, box.snapshot("chat-1", 3, "step"));
        box.execute("chat-1", "echo two > f.txt && echo half > g.txt", T); // the step the dead node left half done

        RemoteExecSandboxExecutor next = web(base); // the node that takes the run over
        assertFalse(next.restoreSnapshot("chat-1", 4), "no snapshot of that step");
        assertEquals("two", next.execute("chat-1", "cat f.txt", T).stdout().strip(), "left as it was");
        assertTrue(next.restoreSnapshot("chat-1", 3));
        assertEquals("one", next.execute("chat-1", "cat f.txt", T).stdout().strip());
        assertEquals("gone", next.execute("chat-1", "test -e g.txt && echo there || echo gone", T).stdout().strip());
    }

    @Test
    void noSnapshotWhileACommandRuns() throws Exception {
        Path base = Files.createDirectories(tmp.resolve("web"));
        RemoteExecSandboxExecutor box = web(base);
        box.execute("chat-1", "echo one > f.txt", T);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<ExecutionResult> running = pool.submit(() -> box.execute("chat-1", "sleep 3", T));
            long end = System.currentTimeMillis() + 10_000;
            while (!box.registryBusy("chat-1") && System.currentTimeMillis() < end) Thread.sleep(20);
            assertEquals(SnapshotOutcome.BUSY, box.snapshot("chat-1", 2, "step"));
            running.get(30, java.util.concurrent.TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertEquals(SnapshotOutcome.TAKEN, box.snapshot("chat-1", 2, "step"));
    }

    @Test
    void perStepSnapshotsCanBeTurnedOffButTheEndOfARunIsKept() throws Exception {
        Path base = Files.createDirectories(tmp.resolve("web"));
        snapshots.replace(store, new Snapshots.Policy(false, org.kendar.llm.snapshot.SnapshotRetention.DEFAULT));
        RemoteExecSandboxExecutor box = web(base);
        box.execute("chat-1", "echo one > f.txt", T);
        assertEquals(SnapshotOutcome.NONE, box.snapshot("chat-1", 2, "step"));
        assertEquals(SnapshotOutcome.TAKEN, box.snapshot("chat-1", 2, "run-end"));
    }

    @Test
    void noContainerNoSnapshot() throws Exception {
        Path base = Files.createDirectories(tmp.resolve("web"));
        assertEquals(SnapshotOutcome.NONE, web(base).snapshot("chat-9", 1, "step"));
    }

    @Test
    void deletingTheChatDeletesItsSnapshotsAndLinks() throws Exception {
        Path base = Files.createDirectories(tmp.resolve("web"));
        RemoteExecSandboxExecutor box = web(base);
        box.execute("chat-1", "echo kept > keep.txt", T);
        box.snapshot("chat-1", 2, "step");
        box.close();
        assertFalse(store.list("chat/chat-1").isEmpty());
        box.deleteWorkDir("chat-1");
        assertTrue(store.list("chat/chat-1").isEmpty());
        assertTrue(store.calls.contains("deleteOwner chat/chat-1"));
        assertTrue(snapshots.links().ofChat("chat-1").isEmpty());
    }

    @Test
    void anExpiredRecordDeletesItsSnapshotsUnlessTheOwnerWasUsedSince() throws Exception {
        Path base = Files.createDirectories(tmp.resolve("web"));
        BackupRecordStore records = new FileBackupRecordStore(k -> base.resolve(k.substring(5) + "/.jllm"), base);
        WorkspaceBackups wb = new WorkspaceBackups(new ChatDirLayout(base), RemoteExecSandboxExecutor.Kind.WEB, base,
                records, snapshots, null);
        var old = wb.importWorkspace("chat/chat-1", new java.io.ByteArrayInputStream(zip("a.txt")), "default", 5, "alice");
        assertEquals(List.of("chat/chat-1"), wb.expireDue(10, h -> null));
        assertTrue(store.list("chat/chat-1").isEmpty(), "unused since: its snapshots go");
        assertTrue(records.get("chat/chat-1").isEmpty());

        wb.importWorkspace("chat/chat-2", new java.io.ByteArrayInputStream(zip("a.txt")), "default", 5, "alice");
        BackupRecord rec = records.get("chat/chat-2").orElseThrow();
        records.put("chat/chat-2", new BackupRecord(null, rec.snapshot(), "default", rec.createdAt() - 1000, 5, "alice"));
        Thread.sleep(5);
        store.save("chat/chat-2", new java.io.ByteArrayInputStream(zip("b.txt"))); // a step after the backup
        assertEquals(List.of("chat/chat-2"), wb.expireDue(10, h -> null));
        assertEquals(2, store.list("chat/chat-2").size(), "used since: the snapshots stay for the snapshot retention");
        assertTrue(records.get("chat/chat-2").isEmpty(), "the record goes");
        assertNotNull(old.id());
    }

    @Test
    void theTarballsOfTheFormerStorageMoveIntoTheStore() throws Exception {
        Path base = Files.createDirectories(tmp.resolve("web"));
        Path old = Files.createDirectories(base.resolve(".backups/chat"));
        Files.write(old.resolve("chat-7.bin"), zip("legacy.txt"));
        RemoteExecSandboxExecutor box = web(base);
        assertEquals(List.of("chat/chat-7"), box.importTarballs(base.resolve(".backups")));
        assertFalse(Files.exists(old.resolve("chat-7.bin")));
        assertEquals("legacy", box.execute("chat-7", "cat legacy.txt", T).stdout().strip());
    }

    @Test
    void userScopeKeyIsMadeFileSafe() {
        assertEquals("user/alice", WorkspaceBackups.storageKey("user/alice"));
        assertEquals("chat/c-1", WorkspaceBackups.storageKey("chat/c-1"));
        String key = WorkspaceBackups.storageKey("user/../../etc/passwd");
        assertTrue(key.startsWith("user/") && key.matches("user/[a-f0-9]{16}"), key);
    }

    private static byte[] zip(String name) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(bos)) {
            z.putNextEntry(new ZipEntry(name));
            z.write("legacy\n".getBytes());
            z.closeEntry();
        }
        return bos.toByteArray();
    }
}
