package org.kendar.llm.snapshot;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * {@link BlobStore} in one directory: an object is the file at its name. Segments are letters, digits and
 * {@code . _ -}, never {@code .} or {@code ..}; writes go to a temporary file moved into place. Temporary files start
 * with {@code .} and are never listed.
 */
final class LocalBlobStore implements BlobStore {

    private static final Pattern SEGMENT = Pattern.compile("[A-Za-z0-9._-]{1,160}");

    private final Path root;

    LocalBlobStore(Path root) {
        this.root = root.toAbsolutePath().normalize();
    }

    Path root() {
        return root;
    }

    private Path fileOf(String name) {
        if (name == null || name.isEmpty()) throw new IllegalArgumentException("Empty object name");
        Path p = root;
        for (String seg : name.split("/", -1)) {
            if (!SEGMENT.matcher(seg).matches() || seg.equals(".") || seg.equals("..") || seg.startsWith(".")) {
                throw new IllegalArgumentException("Invalid object name: " + name);
            }
            p = p.resolve(seg);
        }
        if (!p.normalize().startsWith(root)) throw new IllegalArgumentException("Invalid object name: " + name);
        return p;
    }

    private interface Writer {
        void write(Path tmp) throws IOException;
    }

    private void write(String name, Writer w) throws IOException {
        Path f = fileOf(name);
        Files.createDirectories(f.getParent());
        Path tmp = Files.createTempFile(f.getParent(), ".put", ".tmp");
        try {
            w.write(tmp);
            try {
                Files.move(tmp, f, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    @Override
    public void put(String name, Path file) throws IOException {
        write(name, tmp -> Files.copy(file, tmp, StandardCopyOption.REPLACE_EXISTING));
    }

    @Override
    public void put(String name, byte[] content) throws IOException {
        write(name, tmp -> Files.write(tmp, content));
    }

    @Override
    public InputStream get(String name) throws IOException {
        Path f = fileOf(name);
        if (!Files.isRegularFile(f)) throw new NoSuchFileException(name);
        return Files.newInputStream(f);
    }

    @Override
    public List<Blob> list(String prefix) throws IOException {
        List<Blob> out = new ArrayList<>();
        int slash = prefix.lastIndexOf('/');
        Path dir = slash < 0 ? root : fileOf(prefix.substring(0, slash));
        if (!Files.isDirectory(dir)) return out;
        try (Stream<Path> s = Files.walk(dir)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                if (!Files.isRegularFile(p) || p.getFileName().toString().startsWith(".")) continue;
                String name = root.relativize(p).toString().replace('\\', '/');
                if (!name.startsWith(prefix)) continue;
                try {
                    out.add(new Blob(name, Files.size(p), Files.getLastModifiedTime(p).toMillis()));
                } catch (NoSuchFileException e) {
                    // deleted meanwhile
                }
            }
        } catch (java.io.UncheckedIOException e) {
            if (!(e.getCause() instanceof NoSuchFileException)) throw e.getCause();
        }
        return out;
    }

    @Override
    public List<String> children(String prefix) throws IOException {
        List<String> out = new ArrayList<>();
        Path dir = fileOf(prefix.substring(0, prefix.length() - 1));
        if (!Files.isDirectory(dir)) return out;
        try (Stream<Path> s = Files.list(dir)) {
            s.filter(Files::isDirectory).map(p -> p.getFileName().toString()).filter(n -> !n.startsWith("."))
                    .sorted().forEach(out::add);
        }
        return out;
    }

    @Override
    public boolean delete(String name) throws IOException {
        Path f = fileOf(name);
        boolean gone = Files.deleteIfExists(f);
        // drop directories left empty, up to the root
        for (Path d = f.getParent(); d != null && !d.equals(root) && d.startsWith(root); d = d.getParent()) {
            try {
                Files.delete(d);
            } catch (IOException e) {
                break; // not empty, or gone
            }
        }
        return gone;
    }

    @Override
    public void ping() throws IOException {
        Files.createDirectories(root);
        if (!Files.isWritable(root)) throw new IOException("The snapshot folder " + root + " is not writable");
    }
}
