package org.kendar.llm.snapshot;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HexFormat;

/**
 * Streaming AES-256-GCM of stored objects. Layout: {@code JSC1}, the key id (8 bytes), a random nonce prefix (8 bytes),
 * then chunks of at most 64 KiB of plaintext: a 4-byte length (the high bit marks the last chunk) and the ciphertext
 * with its tag. The nonce of a chunk is the prefix and the chunk number; the header and the last-chunk flag are
 * authenticated, so a reordered, cut or altered object fails to decrypt instead of yielding wrong content.
 */
final class SnapshotCipher {

    static final byte[] MAGIC = "JSC1".getBytes(StandardCharsets.US_ASCII);
    private static final int CHUNK = 64 * 1024;
    private static final int TAG_BITS = 128;
    private static final int LAST = 0x80000000;
    private static final SecureRandom RANDOM = new SecureRandom();

    private SnapshotCipher() {
    }

    /** A stream that encrypts what is written to it into {@code out}; closing it closes {@code out}. */
    static OutputStream encrypt(SnapshotKeys keys, OutputStream out) throws IOException {
        byte[] header = new byte[20];
        System.arraycopy(MAGIC, 0, header, 0, 4);
        System.arraycopy(HexFormat.of().parseHex(keys.currentId()), 0, header, 4, 8);
        byte[] prefix = new byte[8];
        RANDOM.nextBytes(prefix);
        System.arraycopy(prefix, 0, header, 12, 8);
        out.write(header);
        return new Encrypting(out, keys.encryptionKey(), header);
    }

    /**
     * A stream of the plaintext of {@code in}; closing it closes {@code in}.
     *
     * @throws IOException when {@code in} is not an encrypted object or its key is not among {@code keys}
     */
    static InputStream decrypt(SnapshotKeys keys, InputStream in) throws IOException {
        DataInputStream data = new DataInputStream(in);
        byte[] header = new byte[20];
        try {
            data.readFully(header);
        } catch (EOFException e) {
            throw new IOException("Not an encrypted snapshot object (too short)");
        }
        if (!Arrays.equals(Arrays.copyOf(header, 4), MAGIC)) throw new IOException("Not an encrypted snapshot object");
        String id = HexFormat.of().formatHex(header, 4, 12);
        byte[] key = keys.encryptionKey(id);
        if (key == null) {
            throw new IOException("The snapshot was encrypted with another key (id " + id + "): configure it as an "
                    + "older snapshot key");
        }
        return new Decrypting(data, key, header);
    }

    private static Cipher cipher(int mode, byte[] key, byte[] header, long counter, boolean last) throws IOException {
        try {
            byte[] nonce = new byte[12];
            System.arraycopy(header, 12, nonce, 0, 8);
            ByteBuffer.wrap(nonce, 8, 4).putInt((int) counter);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, nonce));
            c.updateAAD(header);
            c.updateAAD(new byte[]{(byte) (last ? 1 : 0)});
            return c;
        } catch (GeneralSecurityException e) {
            throw new IOException("Cannot set up the snapshot cipher", e);
        }
    }

    private static final class Encrypting extends FilterOutputStream {
        private final byte[] key;
        private final byte[] header;
        private final byte[] buf = new byte[CHUNK];
        private int n;
        private long counter;
        private boolean closed;

        Encrypting(OutputStream out, byte[] key, byte[] header) {
            super(out);
            this.key = key;
            this.header = header;
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[]{(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            while (len > 0) {
                if (n == CHUNK) emit(false); // a full chunk followed by more data is not the last one
                int k = Math.min(len, CHUNK - n);
                System.arraycopy(b, off, buf, n, k);
                n += k;
                off += k;
                len -= k;
            }
        }

        private void emit(boolean last) throws IOException {
            if (counter == 0xFFFFFFFFL) throw new IOException("Snapshot object too large");
            byte[] ct;
            try {
                ct = cipher(Cipher.ENCRYPT_MODE, key, header, counter++, last).doFinal(buf, 0, n);
            } catch (GeneralSecurityException e) {
                throw new IOException("Encryption failed", e);
            }
            byte[] len = ByteBuffer.allocate(4).putInt(ct.length | (last ? LAST : 0)).array();
            out.write(len);
            out.write(ct);
            n = 0;
        }

        @Override
        public void flush() throws IOException {
            out.flush();
        }

        @Override
        public void close() throws IOException {
            if (closed) return;
            closed = true;
            try {
                emit(true);
                out.flush();
            } finally {
                out.close();
            }
        }
    }

    private static final class Decrypting extends InputStream {
        private final DataInputStream in;
        private final byte[] key;
        private final byte[] header;
        private byte[] plain = new byte[0];
        private int pos;
        private long counter;
        private boolean done;

        Decrypting(DataInputStream in, byte[] key, byte[] header) {
            this.in = in;
            this.key = key;
            this.header = header;
        }

        private boolean fill() throws IOException {
            while (pos >= plain.length) {
                if (done) return false;
                int word;
                try {
                    word = in.readInt();
                } catch (EOFException e) {
                    throw new IOException("Snapshot object cut short");
                }
                boolean last = (word & LAST) != 0;
                int len = word & ~LAST;
                if (len < TAG_BITS / 8 || len > CHUNK + TAG_BITS / 8) throw new IOException("Corrupt snapshot object");
                byte[] ct = new byte[len];
                try {
                    in.readFully(ct);
                } catch (EOFException e) {
                    throw new IOException("Snapshot object cut short");
                }
                try {
                    plain = cipher(Cipher.DECRYPT_MODE, key, header, counter++, last).doFinal(ct);
                } catch (AEADBadTagException e) {
                    throw new IOException("Snapshot object altered or encrypted with another key");
                } catch (GeneralSecurityException e) {
                    throw new IOException("Decryption failed", e);
                }
                pos = 0;
                if (last) {
                    done = true;
                    if (in.read() != -1) throw new IOException("Data after the end of a snapshot object");
                }
            }
            return true;
        }

        @Override
        public int read() throws IOException {
            return fill() ? plain[pos++] & 0xFF : -1;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) return 0;
            if (!fill()) return -1;
            int k = Math.min(len, plain.length - pos);
            System.arraycopy(plain, pos, b, off, k);
            pos += k;
            return k;
        }

        @Override
        public void close() throws IOException {
            in.close();
        }
    }

    /** Encrypts a small byte array (manifests). */
    static byte[] encryptBytes(SnapshotKeys keys, byte[] plain) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(plain.length + 64);
        try (OutputStream o = encrypt(keys, bos)) {
            o.write(plain);
        }
        return bos.toByteArray();
    }
}
