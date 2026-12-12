package org.kendar.llm.snapshot;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What every {@link WorkspaceSnapshotStore} must do. Each test uses its own owners ({@link #owner}), so a store shared
 * by the tests of a class (a container) is fine.
 */
public abstract class SnapshotStoreContractTest {

    /** The store under test; the same instance within one test. */
    protected abstract WorkspaceSnapshotStore store() throws IOException;

    private final String run = Long.toHexString(System.nanoTime());

    protected String owner(String name) {
        return "chat/" + name + "-" + run;
    }

    /** A zip of the given entries: a name ending with {@code /} is a directory, its value ignored. */
    public static byte[] zip(Map<String, byte[]> entries) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(bos)) {
            for (var e : entries.entrySet()) {
                z.putNextEntry(new ZipEntry(e.getKey()));
                if (!e.getKey().endsWith("/")) z.write(e.getValue());
                z.closeEntry();
            }
        }
        return bos.toByteArray();
    }

    public static Map<String, byte[]> unzip(InputStream in) throws IOException {
        Map<String, byte[]> out = new LinkedHashMap<>();
        try (ZipInputStream z = new ZipInputStream(in)) {
            for (ZipEntry e; (e = z.getNextEntry()) != null; ) out.put(e.getName(), z.readAllBytes());
        }
        return out;
    }

    private static Map<String, byte[]> workspace(String readme) {
        Map<String, byte[]> m = new LinkedHashMap<>();
        m.put("src/", new byte[0]);
        m.put("src/Main.java", "class Main {}".getBytes(StandardCharsets.UTF_8));
        m.put("README.md", readme.getBytes(StandardCharsets.UTF_8));
        byte[] big = new byte[300_000];
        new Random(7).nextBytes(big);
        m.put("data/blob.bin", big);
        m.put("empty.txt", new byte[0]);
        return m;
    }

    private static void assertSame(Map<String, byte[]> expected, Map<String, byte[]> actual) {
        assertEquals(expected.keySet(), actual.keySet());
        for (var e : expected.entrySet()) {
            if (!e.getKey().endsWith("/")) assertArrayEquals(e.getValue(), actual.get(e.getKey()), e.getKey());
        }
    }

    private Map<String, byte[]> restored(WorkspaceSnapshotStore s, String owner, String id) throws IOException {
        try (SnapshotFile f = s.restore(owner, id); InputStream in = f.open()) {
            return unzip(in);
        }
    }

    @Test
    void aSavedWorkspaceComesBackAsItWas() throws IOException {
        WorkspaceSnapshotStore s = store();
        String o = owner("roundtrip");
        Map<String, byte[]> ws = workspace("v1");
        Snapshot snap = s.save(o, new ByteArrayInputStream(zip(ws)));
        assertEquals(o, snap.owner());
        assertTrue(snap.size() >= 300_000, "size " + snap.size());
        assertSame(ws, restored(s, o, snap.id()));
    }

    @Test
    void listIsNewestFirstAndLatestIsTheLastSave() throws IOException, InterruptedException {
        WorkspaceSnapshotStore s = store();
        String o = owner("list");
        Snapshot a = s.save(o, new ByteArrayInputStream(zip(workspace("one"))));
        Thread.sleep(1100); // restic times are per second in some versions
        Snapshot b = s.save(o, new ByteArrayInputStream(zip(workspace("two"))));
        List<Snapshot> all = s.list(o);
        assertEquals(List.of(b.id(), a.id()), all.stream().map(Snapshot::id).toList());
        assertEquals(b.id(), s.latest(o).orElseThrow().id());
        assertEquals("two", new String(restored(s, o, b.id()).get("README.md"), StandardCharsets.UTF_8));
        assertEquals("one", new String(restored(s, o, a.id()).get("README.md"), StandardCharsets.UTF_8));
    }

    @Test
    void aSecondSaveOfAlmostTheSameWorkspaceAddsLittle() throws IOException {
        WorkspaceSnapshotStore s = store();
        String o = owner("incr");
        // big enough for content-defined chunking to show: restic cuts chunks of 512 KiB at least and about 1.5 MiB on
        // average, and the first and last chunks (which hold the changed parts) always differ, so a few MiB would
        // often add more than half again
        byte[] big = new byte[24 * 1024 * 1024];
        new Random(11).nextBytes(big);
        Map<String, byte[]> one = workspace("first");
        one.put("data/large.bin", big);
        Map<String, byte[]> two = workspace("second, longer");
        two.put("data/large.bin", big);
        Snapshot a = s.save(o, new ByteArrayInputStream(zip(one)));
        Snapshot b = s.save(o, new ByteArrayInputStream(zip(two)));
        assertTrue(a.added() > 24_000_000, "first save added " + a.added());
        assertTrue(b.added() < a.added() / 2, "second save added " + b.added() + " of " + a.added());
        assertSame(two, restored(s, o, b.id()));
    }

    @Test
    void ownersAreSeparate() throws IOException {
        WorkspaceSnapshotStore s = store();
        String o1 = owner("sep1"), o2 = "user/sep2-" + run;
        Snapshot a = s.save(o1, new ByteArrayInputStream(zip(workspace("x"))));
        s.save(o2, new ByteArrayInputStream(zip(workspace("y"))));
        assertTrue(s.owners().containsAll(List.of(o1, o2)));
        assertThrows(NoSuchFileException.class, () -> s.restore(o2, a.id()).close());
        assertFalse(s.delete(o2, a.id()));
        assertEquals(1, s.list(o1).size());
    }

    @Test
    void deleteRemovesOneSnapshotAndKeepsTheOthersReadable() throws IOException {
        WorkspaceSnapshotStore s = store();
        String o = owner("del");
        Snapshot a = s.save(o, new ByteArrayInputStream(zip(workspace("a"))));
        Snapshot b = s.save(o, new ByteArrayInputStream(zip(workspace("b"))));
        assertTrue(s.delete(o, a.id()));
        assertFalse(s.delete(o, a.id()));
        assertEquals(List.of(b.id()), s.list(o).stream().map(Snapshot::id).toList());
        assertSame(workspace("b"), restored(s, o, b.id()));
        assertThrows(NoSuchFileException.class, () -> s.restore(o, a.id()).close());
    }

    @Test
    void deleteOwnerRemovesEverything() throws IOException {
        WorkspaceSnapshotStore s = store();
        String o = owner("gone");
        s.save(o, new ByteArrayInputStream(zip(workspace("a"))));
        s.save(o, new ByteArrayInputStream(zip(workspace("b"))));
        assertEquals(2, s.deleteOwner(o));
        assertTrue(s.list(o).isEmpty());
        assertFalse(s.owners().contains(o));
        assertTrue(s.latest(o).isEmpty());
    }

    @Test
    void retentionKeepsTheNewest() throws IOException {
        WorkspaceSnapshotStore s = store();
        String o = owner("ret");
        for (int i = 0; i < 3; i++) s.save(o, new ByteArrayInputStream(zip(workspace("r" + i))));
        Snapshot newest = s.latest(o).orElseThrow();
        List<Snapshot> gone = s.applyRetention(new SnapshotRetention(1, 0), System.currentTimeMillis());
        assertTrue(gone.stream().filter(g -> g.owner().equals(o)).count() >= 2);
        assertEquals(List.of(newest.id()), s.list(o).stream().map(Snapshot::id).toList());
        assertSame(workspace("r2"), restored(s, o, newest.id()));
    }

    @Test
    void anEmptyWorkspaceIsASnapshotToo() throws IOException {
        WorkspaceSnapshotStore s = store();
        String o = owner("empty");
        Snapshot snap = s.save(o, new ByteArrayInputStream(zip(Map.of())));
        assertTrue(restored(s, o, snap.id()).isEmpty());
    }

    @Test
    void invalidOwnersAreRefused() throws IOException {
        WorkspaceSnapshotStore s = store();
        for (String bad : List.of("chat/../x", "x/abc", "chat/", "chat/a/b", "user/a b")) {
            assertThrows(IllegalArgumentException.class, () -> s.list(bad), bad);
        }
    }

    @Test
    void pingAnswers() throws IOException {
        store().ping();
    }
}
