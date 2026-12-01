package org.kendar.llm.harness.sandbox;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.HarnessConfig;
import org.kendar.llm.harness.sandbox.RemoteExecSandboxExecutorTest.FakeDocker;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link WorkspaceBackups} over a fake {@link BigFilesStorage} (memory): the tarball goes through the interface, the
 * record holds the key, restore and expiry use it. Real {@code sandbox-agent.py} behind a fake docker CLI.
 */
class WorkspaceBackupsStorageTest {

    private static final Duration T = Duration.ofSeconds(30);

    /** In memory; records the calls. */
    static final class FakeStorage implements BigFilesStorage {
        final Map<String, byte[]> data = new LinkedHashMap<>();
        final List<String> calls = new ArrayList<>();

        @Override
        public long put(String key, InputStream in) throws IOException {
            calls.add("put " + key);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            in.transferTo(out);
            data.put(key, out.toByteArray());
            return out.size();
        }

        @Override
        public InputStream open(String key) throws IOException {
            calls.add("open " + key);
            byte[] b = data.get(key);
            if (b == null) throw new NoSuchFileException(key);
            return new ByteArrayInputStream(b);
        }

        @Override
        public boolean exists(String key) {
            return data.containsKey(key);
        }

        @Override
        public long size(String key) throws IOException {
            byte[] b = data.get(key);
            if (b == null) throw new NoSuchFileException(key);
            return b.length;
        }

        @Override
        public boolean delete(String key) {
            calls.add("delete " + key);
            return data.remove(key) != null;
        }
    }

    @TempDir
    Path tmp;
    FakeDocker docker;
    final HarnessConfig config = HarnessConfig.defaults();
    final FakeStorage storage = new FakeStorage();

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

    private RemoteExecSandboxExecutor web(Path base, BackupRecordStore store) {
        return new RemoteExecSandboxExecutor(config, docker, null, new ChatDirLayout(base),
                RemoteExecSandboxExecutor.Kind.WEB, base, c -> "alice", null, store, storage);
    }

    @Test
    void theBackupGoesThroughTheStorageAndTheRecordHoldsTheKey() throws Exception {
        Path base = Files.createDirectories(tmp.resolve("web"));
        RemoteExecSandboxExecutor box = web(base, null);
        box.execute("chat-1", "echo kept > keep.txt", T);
        box.close();
        assertEquals(List.of("chat/chat-1"), List.copyOf(storage.data.keySet()));
        assertTrue(storage.data.get("chat/chat-1").length > 0);
        BackupRecord rec = new FileBackupRecordStore(k -> base.resolve("chat-1/.jllm"), base).get("chat/chat-1").orElseThrow();
        assertEquals("chat/chat-1", rec.tarball());
        assertFalse(Files.exists(base.resolve(".backups")), "nothing is written to the default local storage");
    }

    @Test
    void theNextContainerRestoresFromTheStorageAndTheWorkspaceIsStreamedOut() throws Exception {
        Path base = Files.createDirectories(tmp.resolve("web"));
        RemoteExecSandboxExecutor box = web(base, null);
        box.execute("chat-1", "echo kept > keep.txt", T);
        box.close();
        docker.stopDaemon();
        storage.calls.clear();
        assertEquals("kept", web(base, null).execute("chat-1", "cat keep.txt", T).stdout().strip());
        assertTrue(storage.calls.contains("open chat/chat-1"), storage.calls.toString());
    }

    @Test
    void userScopeKeyIsMadeFileSafe() {
        assertEquals("user/alice", WorkspaceBackups.storageKey("user/alice"));
        assertEquals("chat/c-1", WorkspaceBackups.storageKey("chat/c-1"));
        String key = WorkspaceBackups.storageKey("user/../../etc/passwd");
        assertTrue(key.startsWith("user/") && key.matches("user/[a-f0-9]{16}"), key);
    }

    @Test
    void deletingTheChatRemovesItsTarballFromTheStorage() throws Exception {
        Path base = Files.createDirectories(tmp.resolve("web"));
        RemoteExecSandboxExecutor box = web(base, null);
        box.execute("chat-1", "echo kept > keep.txt", T);
        box.close();
        assertTrue(storage.exists("chat/chat-1"));
        box.deleteWorkDir("chat-1");
        assertFalse(storage.exists("chat/chat-1"));
        assertTrue(storage.calls.contains("delete chat/chat-1"));
    }

    @Test
    void anExpiredRecordDeletesItsTarballAndIsCleared() throws Exception {
        Path base = Files.createDirectories(tmp.resolve("web"));
        BackupRecordStore records = new FileBackupRecordStore(k -> base.resolve("chat-1/.jllm"), base);
        WorkspaceBackups wb = new WorkspaceBackups(new ChatDirLayout(base), RemoteExecSandboxExecutor.Kind.WEB, base,
                records, storage);
        storage.put("chat/chat-1", new ByteArrayInputStream(new byte[]{1, 2, 3}));
        records.put("chat/chat-1", new BackupRecord(null, "chat/chat-1", "default", 1, 5, "alice"));
        assertEquals(List.of("chat/chat-1"), wb.expireDue(10, h -> null));
        assertFalse(storage.exists("chat/chat-1"));
        assertTrue(records.get("chat/chat-1").isEmpty());
    }
}
