package org.kendar.llm.web.backup;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;

/**
 * Whole-archive encryption (option {@code encryptArchive}): the zip is wrapped in AES-256-GCM chunks under the key of
 * {@link SecretsCrypto#key} (same PBKDF2 and rounds as {@code secrets.enc}). Streamed, so an archive of any size never
 * sits in memory.
 * <pre>
 * header (28): magic "JLA1" | salt (16) | nonce prefix (4) | chunk size (4, big endian)
 * chunk:       ciphertext (up to chunk size bytes) + GCM tag (16)
 * </pre>
 * Chunk {@code i} uses the nonce {@code prefix | i (8 bytes)} and the associated data {@code header | final flag},
 * so a reordered, dropped, duplicated, truncated or altered chunk fails its tag. The last chunk (possibly empty) has
 * the final flag. A wrong passphrase fails the first chunk: {@link SecretsCrypto.WrongPassphraseException}.
 */
final class ArchiveCrypto {

    static final byte[] MAGIC = {'J', 'L', 'A', '1'};
    private static final int HEADER = 28;
    private static final int TAG = 16;
    private static final int CHUNK = 64 * 1024;
    private static final int MAX_CHUNK = 1024 * 1024;
    private static final SecureRandom RANDOM = new SecureRandom();

    private ArchiveCrypto() {
    }

    /** True when the file starts with the encrypted-archive magic (a zip starts with {@code PK}). */
    static boolean isEncrypted(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            return Arrays.equals(in.readNBytes(MAGIC.length), MAGIC);
        }
    }

    private static byte[] nonce(byte[] prefix, long counter) {
        return ByteBuffer.allocate(12).put(prefix).putLong(counter).array();
    }

    private static byte[] aad(byte[] header, boolean last) {
        byte[] a = Arrays.copyOf(header, HEADER + 1);
        a[HEADER] = (byte) (last ? 1 : 0);
        return a;
    }

    private static byte[] seal(SecretKeySpec key, byte[] header, byte[] prefix, long counter, boolean last, byte[] data, int len)
            throws GeneralSecurityException {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, nonce(prefix, counter)));
        c.updateAAD(aad(header, last));
        return c.doFinal(data, 0, len);
    }

    /** Wraps {@code out}: what is written to the result is encrypted; closing it writes the final chunk and closes {@code out}. */
    static OutputStream encrypt(OutputStream out, char[] passphrase) throws IOException {
        byte[] salt = new byte[16];
        byte[] prefix = new byte[4];
        RANDOM.nextBytes(salt);
        RANDOM.nextBytes(prefix);
        byte[] header = ByteBuffer.allocate(HEADER).put(MAGIC).put(salt).put(prefix).putInt(CHUNK).array();
        SecretKeySpec key;
        try {
            key = SecretsCrypto.key(passphrase, salt);
        } catch (GeneralSecurityException e) {
            throw new IOException("Cannot encrypt the archive: " + e.getMessage(), e);
        }
        out.write(header);
        return new OutputStream() {
            private final byte[] buf = new byte[CHUNK];
            private int n;
            private long counter;
            private boolean closed;

            @Override
            public void write(int b) throws IOException {
                write(new byte[]{(byte) b}, 0, 1);
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                while (len > 0) {
                    if (n == CHUNK) flush(false); // a chunk is final only when nothing follows
                    int k = Math.min(len, CHUNK - n);
                    System.arraycopy(b, off, buf, n, k);
                    n += k;
                    off += k;
                    len -= k;
                }
            }

            private void flush(boolean last) throws IOException {
                try {
                    out.write(seal(key, header, prefix, counter++, last, buf, n));
                } catch (GeneralSecurityException e) {
                    throw new IOException("Cannot encrypt the archive: " + e.getMessage(), e);
                }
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
                    flush(true);
                } finally {
                    out.close();
                }
            }
        };
    }

    /**
     * Decrypts and authenticates the whole file into {@code plain}; on any failure {@code plain} is deleted, so nothing
     * of a wrong or damaged archive survives.
     *
     * @throws SecretsCrypto.WrongPassphraseException the first chunk does not open
     * @throws IOException                             a later chunk fails (damaged or modified), or the header is invalid
     */
    static void decrypt(Path encrypted, Path plain, char[] passphrase) throws IOException {
        boolean ok = false;
        try (InputStream in = Files.newInputStream(encrypted); OutputStream out = Files.newOutputStream(plain)) {
            byte[] header = in.readNBytes(HEADER);
            if (header.length < HEADER || !Arrays.equals(Arrays.copyOf(header, 4), MAGIC)) {
                throw new IOException("The encrypted archive header is not valid");
            }
            ByteBuffer hb = ByteBuffer.wrap(header, 4, HEADER - 4);
            byte[] salt = new byte[16];
            byte[] prefix = new byte[4];
            hb.get(salt);
            hb.get(prefix);
            int chunk = hb.getInt();
            if (chunk <= 0 || chunk > MAX_CHUNK) throw new IOException("The encrypted archive header is not valid");
            if (passphrase == null || passphrase.length == 0) throw new IOException("The archive is encrypted: a passphrase is needed");
            SecretKeySpec key = SecretsCrypto.key(passphrase, salt);
            int size = chunk + TAG;
            byte[] cur = in.readNBytes(size);
            long counter = 0;
            while (true) {
                byte[] next = cur.length < size ? new byte[0] : in.readNBytes(size);
                boolean last = next.length == 0;
                if (cur.length < TAG) throw new IOException("The encrypted archive is truncated");
                try {
                    Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
                    c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, nonce(prefix, counter)));
                    c.updateAAD(aad(header, last));
                    out.write(c.doFinal(cur));
                } catch (javax.crypto.AEADBadTagException e) {
                    if (counter == 0) throw new SecretsCrypto.WrongPassphraseException();
                    throw new IOException("The encrypted archive is damaged or was modified (chunk " + counter + ")", e);
                }
                if (last) break;
                cur = next;
                counter++;
            }
            ok = true;
        } catch (GeneralSecurityException e) {
            throw new IOException("Cannot decrypt the archive: " + e.getMessage(), e);
        } finally {
            if (!ok) Files.deleteIfExists(plain);
        }
    }
}
