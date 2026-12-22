package org.kendar.llm.snapshot;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The operator's snapshot keys: the current one encrypts, it and the older ones decrypt (key rotation: set a new
 * current key and list the old one as older until its snapshots are gone). A key is 32 random bytes, given in base64.
 * Each stored object names the key it was encrypted with by an id derived from the key, so a wrong or missing key
 * gives a clear error rather than garbage. From the key are derived: the AES-256-GCM key, the key of the content
 * names (a keyed hash, so equal files share one object without the name telling anything) and the restic password.
 */
public final class SnapshotKeys {

    private static final SecureRandom RANDOM = new SecureRandom();

    private final byte[] current;
    private final Map<String, byte[]> byId = new LinkedHashMap<>();

    private SnapshotKeys(byte[] current, List<byte[]> older) {
        this.current = current.clone();
        byId.put(idOf(current), this.current);
        for (byte[] k : older) byId.putIfAbsent(idOf(k), k.clone());
    }

    /**
     * @param currentBase64 the key that encrypts (32 bytes in base64)
     * @param olderBase64   keys that only decrypt; may be empty
     * @throws IllegalArgumentException when a key is not 32 bytes of base64
     */
    public static SnapshotKeys of(String currentBase64, List<String> olderBase64) {
        List<byte[]> older = new ArrayList<>();
        if (olderBase64 != null) {
            for (String o : olderBase64) if (o != null && !o.isBlank()) older.add(decode(o));
        }
        return new SnapshotKeys(decode(currentBase64), older);
    }

    /** A new random key in base64. */
    public static String generate() {
        byte[] k = new byte[32];
        RANDOM.nextBytes(k);
        return Base64.getEncoder().encodeToString(k);
    }

    /**
     * The key in {@code file}; when the file does not exist, a new key is written there first (readable by the owner
     * only where the file system allows). For one machine without a configured key.
     */
    public static SnapshotKeys loadOrCreate(Path file) throws IOException {
        if (!Files.isRegularFile(file)) {
            Files.createDirectories(file.toAbsolutePath().getParent());
            Path tmp = Files.createTempFile(file.toAbsolutePath().getParent(), "key", ".tmp");
            try {
                try {
                    Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------"));
                } catch (UnsupportedOperationException e) {
                    // not a POSIX file system (Windows): the directory's permissions apply
                }
                Files.writeString(tmp, generate());
                try {
                    Files.move(tmp, file); // not REPLACE_EXISTING: a key written meanwhile by another process wins
                } catch (java.nio.file.FileAlreadyExistsException e) {
                    // fine: read the one that is there
                }
            } finally {
                Files.deleteIfExists(tmp);
            }
        }
        return of(Files.readString(file).strip(), List.of());
    }

    private static byte[] decode(String b64) {
        if (b64 == null || b64.isBlank()) throw new IllegalArgumentException("Empty snapshot key");
        byte[] k;
        try {
            k = Base64.getDecoder().decode(b64.strip());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("The snapshot key is not base64");
        }
        if (k.length != 32) throw new IllegalArgumentException("A snapshot key is 32 bytes (it is " + k.length + ")");
        return k;
    }

    static byte[] hmac(byte[] key, byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] derive(byte[] key, String purpose) {
        return hmac(key, purpose.getBytes(StandardCharsets.UTF_8));
    }

    static String idOf(byte[] key) {
        return HexFormat.of().formatHex(derive(key, "jllm-snapshot-id"), 0, 8);
    }

    /** Id of the current key (16 hex). */
    public String currentId() {
        return idOf(current);
    }

    /** The AES key of the current key. */
    byte[] encryptionKey() {
        return derive(current, "jllm-snapshot-enc");
    }

    /** The AES key of the key with this id; null when the operator gave no such key. */
    byte[] encryptionKey(String id) {
        byte[] k = byId.get(id);
        return k == null ? null : derive(k, "jllm-snapshot-enc");
    }

    /** A {@link Mac} keyed for content names (of the current key). */
    Mac nameMac() {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(derive(current, "jllm-snapshot-name"), "HmacSHA256"));
            return mac;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The restic repository password derived from the current key (hex). */
    public String resticPassword() {
        return HexFormat.of().formatHex(derive(current, "jllm-snapshot-restic"));
    }
}
