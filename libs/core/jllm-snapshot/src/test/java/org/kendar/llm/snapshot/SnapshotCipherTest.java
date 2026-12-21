package org.kendar.llm.snapshot;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class SnapshotCipherTest {

    private final SnapshotKeys keys = SnapshotKeys.of(SnapshotKeys.generate(), List.of());

    private byte[] encrypt(byte[] plain) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (OutputStream o = SnapshotCipher.encrypt(keys, bos)) {
            o.write(plain);
        }
        return bos.toByteArray();
    }

    private byte[] decrypt(byte[] ct) throws IOException {
        try (InputStream in = SnapshotCipher.decrypt(keys, new ByteArrayInputStream(ct))) {
            return in.readAllBytes();
        }
    }

    @Test
    void roundTripsAtChunkBoundaries() throws IOException {
        Random r = new Random(1);
        for (int size : new int[]{0, 1, 65535, 65536, 65537, 3 * 65536, 200_001}) {
            byte[] p = new byte[size];
            r.nextBytes(p);
            assertArrayEquals(p, decrypt(encrypt(p)), "size " + size);
        }
    }

    @Test
    void aCutObjectFails() throws IOException {
        byte[] ct = encrypt(new byte[3 * 65536 + 10]);
        // drop the last chunk entirely: what is left still parses chunk by chunk, but has no last chunk
        int lastChunk = 20 + 3 * (4 + 65536 + 16);
        assertThrows(IOException.class, () -> decrypt(Arrays.copyOf(ct, lastChunk)));
        assertThrows(IOException.class, () -> decrypt(Arrays.copyOf(ct, ct.length - 1)));
    }

    @Test
    void reorderedChunksFail() throws IOException {
        byte[] ct = encrypt(new byte[2 * 65536 + 10]);
        int len = 4 + 65536 + 16;
        byte[] swapped = ct.clone();
        System.arraycopy(ct, 20, swapped, 20 + len, len);
        System.arraycopy(ct, 20 + len, swapped, 20, len);
        assertThrows(IOException.class, () -> decrypt(swapped));
    }

    @Test
    void notAnObjectFails() {
        assertThrows(IOException.class, () -> decrypt("plain text, not encrypted at all".getBytes()));
    }
}
