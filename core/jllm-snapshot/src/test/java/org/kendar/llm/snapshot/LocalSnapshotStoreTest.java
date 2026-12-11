package org.kendar.llm.snapshot;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class LocalSnapshotStoreTest extends SnapshotStoreContractTest {

    private static final String KEY = SnapshotKeys.generate();

    @TempDir
    Path dir;

    private WorkspaceSnapshotStore store;

    @Override
    protected WorkspaceSnapshotStore store() {
        if (store == null) store = new LocalSnapshotStore(dir, SnapshotKeys.of(KEY, List.of()));
        return store;
    }

    private List<Path> files() throws IOException {
        try (Stream<Path> s = Files.walk(dir)) {
            return s.filter(Files::isRegularFile).toList();
        }
    }

    @Test
    void nothingIsStoredInTheClear() throws IOException {
        byte[] secret = "TOP-SECRET-CONTENT-1234567890".repeat(50).getBytes(StandardCharsets.UTF_8);
        store().save("chat/clear", new ByteArrayInputStream(zip(Map.of("notes/secret-name.txt", secret))));
        for (Path f : files()) {
            String raw = new String(Files.readAllBytes(f), StandardCharsets.ISO_8859_1);
            assertFalse(raw.contains("TOP-SECRET"), f.toString());
            assertFalse(raw.contains("secret-name"), f.toString());
            assertFalse(f.toString().contains("secret-name"), f.toString());
        }
    }

    @Test
    void anotherKeyCannotReadAndAnOlderKeyStillCan() throws IOException {
        Snapshot s = store().save("chat/keys", new ByteArrayInputStream(zip(Map.of("a.txt", "hello".getBytes()))));
        var other = new LocalSnapshotStore(dir, SnapshotKeys.of(SnapshotKeys.generate(), List.of()), Duration.ZERO);
        IOException e = assertThrows(IOException.class, () -> other.restore("chat/keys", s.id()).close());
        assertTrue(e.getMessage().contains("another key"), e.getMessage());
        var rotated = new LocalSnapshotStore(dir, SnapshotKeys.of(SnapshotKeys.generate(), List.of(KEY)), Duration.ZERO);
        try (SnapshotFile f = rotated.restore("chat/keys", s.id())) {
            assertArrayEquals("hello".getBytes(), unzip(f.open()).get("a.txt"));
        }
    }

    @Test
    void alteredContentFailsInsteadOfGivingWrongFiles() throws IOException {
        Snapshot s = store().save("chat/tamper", new ByteArrayInputStream(zip(Map.of("a.txt", "x".repeat(5000).getBytes()))));
        for (Path f : files()) {
            if (!f.toString().replace('\\', '/').contains("/b/")) continue;
            byte[] b = Files.readAllBytes(f);
            b[b.length - 20] ^= 1;
            Files.write(f, b);
        }
        assertThrows(IOException.class, () -> store().restore("chat/tamper", s.id()).close());
    }

    @Test
    void contentNoSnapshotUsesGoesAfterTheGrace() throws IOException {
        String o = "chat/grace";
        var kept = new LocalSnapshotStore(dir, SnapshotKeys.of(KEY, List.of()), Duration.ofHours(1));
        Snapshot a = kept.save(o, new ByteArrayInputStream(zip(Map.of("a.txt", "AAAA".getBytes()))));
        kept.save(o, new ByteArrayInputStream(zip(Map.of("b.txt", "BBBB".getBytes()))));
        long blobs = files().stream().filter(f -> f.toString().replace('\\', '/').contains("/b/")).count();
        assertTrue(kept.delete(o, a.id()));
        // within the grace: the content of a stays (a concurrent save may be reusing it)
        assertEquals(blobs, files().stream().filter(f -> f.toString().replace('\\', '/').contains("/b/")).count());
        // no grace: it goes
        new LocalSnapshotStore(dir, SnapshotKeys.of(KEY, List.of()), Duration.ZERO).collect(o);
        assertEquals(blobs - 1, files().stream().filter(f -> f.toString().replace('\\', '/').contains("/b/")).count());
    }

    @Test
    void aGeneratedKeyIsKeptAndReused() throws IOException {
        Path keyFile = dir.resolve("k/.snapshot-key");
        SnapshotKeys a = SnapshotKeys.loadOrCreate(keyFile);
        SnapshotKeys b = SnapshotKeys.loadOrCreate(keyFile);
        assertEquals(a.currentId(), b.currentId());
    }
}
