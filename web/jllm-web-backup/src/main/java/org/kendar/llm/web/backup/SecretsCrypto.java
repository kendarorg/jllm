package org.kendar.llm.web.backup;

import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;

/**
 * {@code secrets.enc}: AES-256-GCM under a key derived from the passphrase given at backup time (PBKDF2-HMAC-SHA256,
 * 210000 rounds, random salt), never under the instance key. Layout: magic, salt (16), iv (12), ciphertext + tag. A
 * wrong passphrase fails the tag: {@link WrongPassphraseException}.
 */
final class SecretsCrypto {

    private static final byte[] MAGIC = {'J', 'S', 'E', '1'};
    private static final int ROUNDS = 210_000;
    private static final SecureRandom RANDOM = new SecureRandom();

    private SecretsCrypto() {
    }

    /** The passphrase did not open the secrets. */
    static final class WrongPassphraseException extends IOException {
        WrongPassphraseException() {
            super("The passphrase does not open this archive (wrong passphrase, or the data was modified)");
        }
    }

    static byte[] encrypt(byte[] plain, char[] passphrase) throws IOException {
        byte[] salt = new byte[16];
        byte[] iv = new byte[12];
        RANDOM.nextBytes(salt);
        RANDOM.nextBytes(iv);
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key(passphrase, salt), new GCMParameterSpec(128, iv));
            byte[] ct = c.doFinal(plain);
            return ByteBuffer.allocate(MAGIC.length + salt.length + iv.length + ct.length)
                    .put(MAGIC).put(salt).put(iv).put(ct).array();
        } catch (GeneralSecurityException e) {
            throw new IOException("Cannot encrypt the secrets: " + e.getMessage(), e);
        }
    }

    static byte[] decrypt(byte[] data, char[] passphrase) throws IOException {
        if (data.length < MAGIC.length + 16 + 12 + 16 || data[0] != MAGIC[0] || data[1] != MAGIC[1] || data[2] != MAGIC[2]
                || data[3] != MAGIC[3]) {
            throw new IOException("secrets.enc is not valid");
        }
        byte[] salt = java.util.Arrays.copyOfRange(data, 4, 20);
        byte[] iv = java.util.Arrays.copyOfRange(data, 20, 32);
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key(passphrase, salt), new GCMParameterSpec(128, iv));
            return c.doFinal(data, 32, data.length - 32);
        } catch (javax.crypto.AEADBadTagException e) {
            throw new WrongPassphraseException();
        } catch (GeneralSecurityException e) {
            throw new IOException("Cannot decrypt the secrets: " + e.getMessage(), e);
        }
    }

    /** The key of a passphrase and salt; shared with {@link ArchiveCrypto}: one KDF for both. */
    static SecretKeySpec key(char[] passphrase, byte[] salt) throws GeneralSecurityException {
        PBEKeySpec spec = new PBEKeySpec(passphrase, salt, ROUNDS, 256);
        try {
            return new SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded(), "AES");
        } finally {
            spec.clearPassword();
        }
    }
}
