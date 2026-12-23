package org.kendar.llm.web.backup;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/** The archive: round trip, checksums, format version, unsafe names (zip-slip), secrets encryption. */
class ArchiveTest {

    @TempDir
    Path tmp;

    private Path write(String name, Map<String, String> entries) throws IOException {
        Path f = tmp.resolve(name);
        try (OutputStream out = Files.newOutputStream(f)) {
            Archive.Writer w = new Archive.Writer(out);
            for (var e : entries.entrySet()) w.bytes(e.getKey(), e.getValue().getBytes(StandardCharsets.UTF_8));
            w.stream("files/chats/c1/a.txt", new ByteArrayInputStream("hello".getBytes(StandardCharsets.UTF_8)));
            w.finish("2026-12-03T00:00:00Z", "admin", "test", "file", List.of("roles"), Map.of("roles", 1));
            w.close();
        }
        return f;
    }

    @Test
    void roundTripAndChecksums() throws Exception {
        Path f = write("a.zip", Map.of("roles.json", "[]"));
        try (Archive.Reader r = Archive.Reader.open(f)) {
            r.verify();
            assertEquals("file", r.manifest().storeKind());
            assertEquals(5, r.manifest().filesBytes());
            assertEquals("[]", new String(r.bytes("roles.json"), StandardCharsets.UTF_8));
            assertTrue(r.names("files/").contains("files/chats/c1/a.txt"));
            assertFalse(r.has("manifest.json"), "the manifest is not an entry to read");
        }
    }

    @Test
    void flippedByteIsRefused() throws Exception {
        Path f = write("a.zip", Map.of("roles.json", "[1,2,3]"));
        // rewrite the archive with one entry changed but the old manifest
        Path bad = tmp.resolve("bad.zip");
        try (Archive.Reader r = Archive.Reader.open(f); ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(bad))) {
            for (String n : r.names()) {
                z.putNextEntry(new ZipEntry(n));
                z.write(n.equals("roles.json") ? "[1,2,4]".getBytes(StandardCharsets.UTF_8) : r.bytes(n));
                z.closeEntry();
            }
            z.putNextEntry(new ZipEntry("manifest.json"));
            z.write(Archive.MAPPER.writeValueAsBytes(r.manifest()));
            z.closeEntry();
        }
        try (Archive.Reader r = Archive.Reader.open(bad)) {
            IOException e = assertThrows(IOException.class, r::verify);
            assertTrue(e.getMessage().contains("Checksum mismatch in roles.json"), e.getMessage());
        }
    }

    @Test
    void extraEntryIsRefused() throws Exception {
        Path f = write("a.zip", Map.of("roles.json", "[]"));
        Path bad = tmp.resolve("extra.zip");
        try (Archive.Reader r = Archive.Reader.open(f); ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(bad))) {
            for (String n : r.names()) {
                z.putNextEntry(new ZipEntry(n));
                z.write(r.bytes(n));
                z.closeEntry();
            }
            z.putNextEntry(new ZipEntry("users.json"));
            z.write("[]".getBytes(StandardCharsets.UTF_8));
            z.closeEntry();
            z.putNextEntry(new ZipEntry("manifest.json"));
            z.write(Archive.MAPPER.writeValueAsBytes(r.manifest()));
            z.closeEntry();
        }
        try (Archive.Reader r = Archive.Reader.open(bad)) {
            assertTrue(assertThrows(IOException.class, r::verify).getMessage().contains("do not match the manifest"));
        }
    }

    @Test
    void unsafeNamesAreRefusedOnReadAndWrite() throws Exception {
        for (String name : List.of("../evil.txt", "/abs.txt", "a/../../b", "C:/x", "a\\b", "a//b", "dir/", "a/./b")) {
            Path zip = tmp.resolve("slip" + Math.abs(name.hashCode()) + ".zip");
            try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(zip))) {
                z.putNextEntry(new ZipEntry(name));
                z.write(1);
                z.closeEntry();
                z.putNextEntry(new ZipEntry("manifest.json"));
                z.write("{}".getBytes(StandardCharsets.UTF_8));
                z.closeEntry();
            }
            assertThrows(IOException.class, () -> Archive.Reader.open(zip).close(), name);
            assertThrows(IllegalArgumentException.class, () -> {
                Archive.Writer w = new Archive.Writer(new ByteArrayOutputStream());
                w.bytes(name, new byte[0]);
            }, name);
        }
    }

    @Test
    void notAnArchiveAndWrongVersion() throws Exception {
        Path junk = tmp.resolve("junk.zip");
        Files.writeString(junk, "not a zip");
        assertThrows(IOException.class, () -> Archive.Reader.open(junk).close());
        Path noManifest = tmp.resolve("nm.zip");
        try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(noManifest))) {
            z.putNextEntry(new ZipEntry("roles.json"));
            z.write(1);
            z.closeEntry();
        }
        assertTrue(assertThrows(IOException.class, () -> Archive.Reader.open(noManifest).close()).getMessage().contains("no manifest"));
        Path v9 = tmp.resolve("v9.zip");
        try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(v9))) {
            z.putNextEntry(new ZipEntry("manifest.json"));
            z.write(Archive.MAPPER.writeValueAsBytes(new BackupManifest(9, "x", "x", "x", "file", List.of(), Map.of(), 0, Map.of())));
            z.closeEntry();
        }
        assertTrue(assertThrows(IOException.class, () -> Archive.Reader.open(v9).close()).getMessage().contains("Unsupported archive format 9"));
    }

    @Test
    void secretsNeedTheRightPassphrase() throws Exception {
        byte[] plain = "{\"token\":\"s3cret\"}".getBytes(StandardCharsets.UTF_8);
        byte[] enc = SecretsCrypto.encrypt(plain, "correct horse".toCharArray());
        assertFalse(new String(enc, StandardCharsets.ISO_8859_1).contains("s3cret"), "no plain text in the file");
        assertArrayEquals(plain, SecretsCrypto.decrypt(enc, "correct horse".toCharArray()));
        assertThrows(SecretsCrypto.WrongPassphraseException.class, () -> SecretsCrypto.decrypt(enc, "wrong".toCharArray()));
        byte[] flipped = enc.clone();
        flipped[flipped.length - 1] ^= 1;
        assertThrows(SecretsCrypto.WrongPassphraseException.class, () -> SecretsCrypto.decrypt(flipped, "correct horse".toCharArray()));
        assertNotEquals(new String(enc, StandardCharsets.ISO_8859_1),
                new String(SecretsCrypto.encrypt(plain, "correct horse".toCharArray()), StandardCharsets.ISO_8859_1), "random salt and iv");
    }
}
