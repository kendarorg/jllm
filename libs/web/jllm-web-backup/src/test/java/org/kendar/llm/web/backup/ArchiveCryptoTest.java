package org.kendar.llm.web.backup;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/** Whole-archive encryption: round trip, sizes around the chunk boundary, wrong passphrase, tampering, truncation. */
class ArchiveCryptoTest {

    private static final char[] PASS = "correct horse battery".toCharArray();

    @TempDir
    Path tmp;

    private Path encrypt(String name, byte[] data, char[] pass) throws IOException {
        Path f = tmp.resolve(name);
        try (OutputStream out = ArchiveCrypto.encrypt(Files.newOutputStream(f), pass)) {
            out.write(data, 0, data.length / 2);
            out.write(data, data.length / 2, data.length - data.length / 2);
        }
        return f;
    }

    private static byte[] random(int n) {
        byte[] b = new byte[n];
        new Random(n).nextBytes(b);
        return b;
    }

    @Test
    void roundTripAroundTheChunkBoundary() throws Exception {
        for (int n : new int[]{0, 1, 65535, 65536, 65537, 131072, 200_000}) {
            byte[] data = random(n);
            Path enc = encrypt("e" + n, data, PASS);
            assertTrue(ArchiveCrypto.isEncrypted(enc));
            Path plain = tmp.resolve("p" + n);
            ArchiveCrypto.decrypt(enc, plain, PASS);
            assertArrayEquals(data, Files.readAllBytes(plain), "size " + n);
        }
    }

    @Test
    void randomSaltAndNonce() throws Exception {
        byte[] data = random(1000);
        assertFalse(Arrays.equals(Files.readAllBytes(encrypt("a", data, PASS)), Files.readAllBytes(encrypt("b", data, PASS))));
    }

    @Test
    void aPlainZipIsNotEncrypted() throws Exception {
        Path z = tmp.resolve("a.zip");
        try (OutputStream out = Files.newOutputStream(z)) {
            Archive.Writer w = new Archive.Writer(out);
            w.finish("2026-12-10T00:00:00Z", "admin", "test", "file", java.util.List.of(), java.util.Map.of());
            w.close();
        }
        assertFalse(ArchiveCrypto.isEncrypted(z));
    }

    @Test
    void wrongPassphraseIsRefusedAndLeavesNothing() throws Exception {
        Path enc = encrypt("e", random(150_000), PASS);
        Path plain = tmp.resolve("p");
        assertThrows(SecretsCrypto.WrongPassphraseException.class, () -> ArchiveCrypto.decrypt(enc, plain, "another passphrase".toCharArray()));
        assertFalse(Files.exists(plain));
        assertThrows(IOException.class, () -> ArchiveCrypto.decrypt(enc, plain, null));
        assertFalse(Files.exists(plain));
    }

    @Test
    void anyModifiedByteIsDetected() throws Exception {
        byte[] enc = Files.readAllBytes(encrypt("e", random(150_000), PASS));
        for (int pos : new int[]{5, 30, 70_000, 140_000, enc.length - 1}) {
            byte[] bad = enc.clone();
            bad[pos] ^= 1;
            Path f = tmp.resolve("bad" + pos);
            Files.write(f, bad);
            Path plain = tmp.resolve("pl" + pos);
            assertThrows(IOException.class, () -> ArchiveCrypto.decrypt(f, plain, PASS), "byte " + pos);
            assertFalse(Files.exists(plain), "no partial output for byte " + pos);
        }
    }

    @Test
    void truncationAndReorderingAreDetected() throws Exception {
        byte[] enc = Files.readAllBytes(encrypt("e", random(200_000), PASS));
        int chunk = 64 * 1024 + 16;
        // cut at a chunk boundary: the new last chunk was not sealed as final
        Path cut = tmp.resolve("cut");
        Files.write(cut, Arrays.copyOf(enc, 28 + chunk));
        assertThrows(IOException.class, () -> ArchiveCrypto.decrypt(cut, tmp.resolve("p1"), PASS));
        // cut inside a chunk
        Path cut2 = tmp.resolve("cut2");
        Files.write(cut2, Arrays.copyOf(enc, enc.length - 5));
        assertThrows(IOException.class, () -> ArchiveCrypto.decrypt(cut2, tmp.resolve("p2"), PASS));
        // chunks 1 and 2 swapped
        byte[] swapped = enc.clone();
        System.arraycopy(enc, 28 + chunk, swapped, 28, chunk);
        System.arraycopy(enc, 28, swapped, 28 + chunk, chunk);
        Path sw = tmp.resolve("sw");
        Files.write(sw, swapped);
        assertThrows(IOException.class, () -> ArchiveCrypto.decrypt(sw, tmp.resolve("p3"), PASS));
        assertFalse(Files.exists(tmp.resolve("p1")) || Files.exists(tmp.resolve("p2")) || Files.exists(tmp.resolve("p3")));
    }
}
