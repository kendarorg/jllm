package org.kendar.llm.harness.sandbox;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class LocalBigFilesStorageTest {

    @TempDir
    Path tmp;

    private static InputStream in(String s) {
        return new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void putOpenExistsSizeDelete() throws IOException {
        LocalBigFilesStorage s = new LocalBigFilesStorage(tmp.resolve("store"));
        assertFalse(s.exists("chat/c1"));
        assertEquals(5, s.put("chat/c1", in("hello")));
        assertTrue(s.exists("chat/c1"));
        assertEquals(5, s.size("chat/c1"));
        try (InputStream is = s.open("chat/c1")) {
            assertEquals("hello", new String(is.readAllBytes(), StandardCharsets.UTF_8));
        }
        assertTrue(s.delete("chat/c1"));
        assertFalse(s.delete("chat/c1"));
        assertFalse(s.exists("chat/c1"));
        assertThrows(NoSuchFileException.class, () -> s.open("chat/c1"));
        assertThrows(NoSuchFileException.class, () -> s.size("chat/c1"));
    }

    @Test
    void keysAreOpaqueAndNeverCollide() throws IOException {
        LocalBigFilesStorage s = new LocalBigFilesStorage(tmp);
        s.put("a", in("1"));
        s.put("a/b", in("2"));
        assertEquals(1, s.size("a"));
        assertEquals(1, s.size("a/b"));
    }

    @Test
    void putReplacesAndLeavesNoTemporaryFile() throws IOException {
        LocalBigFilesStorage s = new LocalBigFilesStorage(tmp);
        s.put("user/u", in("one"));
        s.put("user/u", in("three!"));
        assertEquals(6, s.size("user/u"));
        try (Stream<Path> files = Files.walk(tmp)) {
            assertEquals(List.of("u.bin"), files.filter(Files::isRegularFile).map(p -> p.getFileName().toString()).toList());
        }
    }

    @Test
    void aFailingStreamKeepsTheOldContentAndLeavesNothingBehind() throws IOException {
        LocalBigFilesStorage s = new LocalBigFilesStorage(tmp);
        s.put("chat/c", in("old"));
        InputStream broken = new InputStream() {
            int n;

            @Override
            public int read() throws IOException {
                if (n++ < 3) return 'x';
                throw new IOException("boom");
            }
        };
        assertThrows(IOException.class, () -> s.put("chat/c", broken));
        try (InputStream is = s.open("chat/c")) {
            assertEquals("old", new String(is.readAllBytes(), StandardCharsets.UTF_8));
        }
        try (Stream<Path> files = Files.walk(tmp)) {
            assertEquals(1, files.filter(Files::isRegularFile).count());
        }
    }

    @Test
    void keysThatLeaveTheRootOrAreMalformedAreRefused() {
        Path root = tmp.resolve("store");
        LocalBigFilesStorage s = new LocalBigFilesStorage(root);
        for (String bad : new String[]{"", "..", "../x", "a/../../x", "a/..", "/abs", "a//b", "a/", "./a", "a\\b", "a/b\0c",
                "C:/x", "a b", "chat/" + "x".repeat(129)}) {
            assertThrows(IllegalArgumentException.class, () -> s.put(bad, in("x")), bad);
            assertThrows(IllegalArgumentException.class, () -> s.open(bad), bad);
            assertThrows(IllegalArgumentException.class, () -> s.exists(bad), bad);
            assertThrows(IllegalArgumentException.class, () -> s.delete(bad), bad);
        }
        assertThrows(IllegalArgumentException.class, () -> s.put(null, in("x")));
        assertFalse(Files.exists(tmp.resolve("x.bin")));
        assertFalse(Files.exists(root), "a refused key creates nothing");
    }
}
