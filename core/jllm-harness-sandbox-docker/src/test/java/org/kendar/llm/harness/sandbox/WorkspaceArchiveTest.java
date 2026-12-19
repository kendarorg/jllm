package org.kendar.llm.harness.sandbox;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class WorkspaceArchiveTest {

    @TempDir
    Path tmp;

    private static byte[] zip(String... nameContent) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(bytes)) {
            for (int i = 0; i < nameContent.length; i += 2) {
                z.putNextEntry(new ZipEntry(nameContent[i]));
                z.write(nameContent[i + 1].getBytes(StandardCharsets.UTF_8));
                z.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    private static int unpack(byte[] zip, Path dir) throws IOException {
        return WorkspaceArchive.unpack(new ByteArrayInputStream(zip), dir);
    }

    private static void assertNoStaging(Path dir) throws IOException {
        try (var s = Files.list(dir)) {
            assertTrue(s.noneMatch(p -> p.getFileName().toString().startsWith(WorkspaceArchive.STAGING_PREFIX)),
                    "the staging directory is removed");
        }
    }

    @Test
    void aBadEntryLaterInTheArchiveLeavesTheDestinationAsItWas() throws Exception {
        Path dst = Files.createDirectories(tmp.resolve("dst"));
        Files.writeString(dst.resolve("a.txt"), "old");
        byte[] bad = zip("a.txt", "new", "../escape.txt", "x");
        assertThrows(IOException.class, () -> unpack(bad, dst));
        assertEquals("old", Files.readString(dst.resolve("a.txt")), "nothing was moved in place");
        assertFalse(Files.exists(tmp.resolve("escape.txt")));
        assertNoStaging(dst);
    }

    @Test
    void aTruncatedArchiveLeavesTheDestinationAsItWas() throws Exception {
        Path dst = Files.createDirectories(tmp.resolve("dst"));
        Files.writeString(dst.resolve("a.txt"), "old");
        byte[] whole = zip("a.txt", "new", "b.txt", "x".repeat(10_000));
        byte[] cut = Arrays.copyOf(whole, whole.length / 2);
        try {
            unpack(cut, dst);
        } catch (IOException expected) {
            // a truncated stream may also just end early: either way a.txt is not half-replaced
        }
        String a = Files.readString(dst.resolve("a.txt"));
        assertTrue(a.equals("old") || a.equals("new"), a);
        assertNoStaging(dst);
    }

    @Test
    void aFileWhereTheArchiveNeedsADirectoryRefusesBeforeAnythingMoves() throws Exception {
        Path dst = Files.createDirectories(tmp.resolve("dst"));
        Files.writeString(dst.resolve("a.txt"), "old");
        Files.writeString(dst.resolve("sub"), "a file, not a directory");
        assertThrows(IOException.class, () -> unpack(zip("a.txt", "new", "sub/b.txt", "x"), dst));
        assertEquals("old", Files.readString(dst.resolve("a.txt")));
        assertNoStaging(dst);
    }

    @Test
    void protectedDirectoriesAreSkippedWhateverTheirSpelling() throws Exception {
        Path dst = Files.createDirectories(tmp.resolve("dst"));
        int n = unpack(zip(".GIT/config", "evil", ".git./hooks/pre-commit", "evil", ".Jllm/settings.json", "evil",
                "src/ok.txt", "ok"), dst);
        assertEquals(1, n);
        assertEquals("ok", Files.readString(dst.resolve("src/ok.txt")));
        try (var s = Files.list(dst)) {
            assertEquals(1, s.count(), "only src");
        }
    }

    @Test
    void withoutHostProtectedStreams() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        WorkspaceArchive.withoutHostProtected(new ByteArrayInputStream(zip(".git/config", "x", "a.txt", "y")), out);
        Path dst = Files.createDirectories(tmp.resolve("dst"));
        assertEquals(1, unpack(out.toByteArray(), dst));
        assertEquals(1L, WorkspaceArchive.totalBytes(new ByteArrayInputStream(out.toByteArray())));
    }
}
