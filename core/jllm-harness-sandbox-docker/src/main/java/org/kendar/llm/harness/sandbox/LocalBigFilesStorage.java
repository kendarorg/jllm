package org.kendar.llm.harness.sandbox;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.regex.Pattern;

/**
 * {@link BigFilesStorage} on one directory ({@code sandbox.backups.path}). A key is made of segments separated by
 * {@code /}, each of letters, digits, {@code . _ -} (at most 128 characters, never {@code .} or {@code ..}); the file
 * is {@code <root>/<segments>.bin}, so {@code a} and {@code a/b} never collide. Anything else, including a key that
 * would leave the root, is refused. Writes go to a temporary file in the same directory and are moved into place.
 */
public final class LocalBigFilesStorage implements BigFilesStorage {

    private static final Pattern SEGMENT = Pattern.compile("[A-Za-z0-9._-]{1,128}");
    private static final String SUFFIX = ".bin";

    private final Path root;

    public LocalBigFilesStorage(Path root) {
        this.root = root.toAbsolutePath().normalize();
    }

    public Path root() {
        return root;
    }

    /** The file of a key. @throws IllegalArgumentException for a key that is not valid */
    Path fileOf(String key) {
        if (key == null || key.isEmpty()) throw new IllegalArgumentException("Empty storage key");
        Path p = root;
        for (String seg : key.split("/", -1)) {
            if (!SEGMENT.matcher(seg).matches() || seg.equals(".") || seg.equals("..")) {
                throw new IllegalArgumentException("Invalid storage key: " + key);
            }
            p = p.resolve(seg);
        }
        Path f = p.resolveSibling(p.getFileName() + SUFFIX).normalize();
        if (!f.startsWith(root)) throw new IllegalArgumentException("Invalid storage key: " + key);
        return f;
    }

    @Override
    public long put(String key, InputStream in) throws IOException {
        Path f = fileOf(key);
        Files.createDirectories(f.getParent());
        Path tmp = Files.createTempFile(f.getParent(), "put", ".tmp");
        try {
            long n = Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
            try {
                Files.move(tmp, f, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING);
            }
            return n;
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    @Override
    public InputStream open(String key) throws IOException {
        Path f = fileOf(key);
        if (!Files.isRegularFile(f)) throw new NoSuchFileException(key);
        return Files.newInputStream(f);
    }

    @Override
    public boolean exists(String key) {
        return Files.isRegularFile(fileOf(key));
    }

    @Override
    public long size(String key) throws IOException {
        Path f = fileOf(key);
        if (!Files.isRegularFile(f)) throw new NoSuchFileException(key);
        return Files.size(f);
    }

    @Override
    public boolean delete(String key) throws IOException {
        return Files.deleteIfExists(fileOf(key));
    }
}
