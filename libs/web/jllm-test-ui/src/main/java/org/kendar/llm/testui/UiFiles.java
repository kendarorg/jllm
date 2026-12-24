package org.kendar.llm.testui;

import org.graalvm.polyglot.io.FileSystem;

import java.io.IOException;
import java.net.URI;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.AccessMode;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileAttribute;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * The files the scripts are imported from: those of the web UI on the disk, and in its folder {@code plugins}, where the
 * browser finds them, those the backend serves for the plugins. So a relative import means the same as in the browser.
 */
final class UiFiles implements FileSystem {

    private final FileSystem disk = FileSystem.newDefaultFileSystem();
    private final Path plugins;
    private final UiBackend backend;
    /** The copies of the files of the plugins; the scripts keep their own path. */
    private final Map<Path, Path> copies = new HashMap<>();

    /** @param root the real path of the static files of the web UI */
    UiFiles(Path root, UiBackend backend) {
        plugins = root.resolve("plugins");
        this.backend = backend;
    }

    private boolean ofPlugin(Path path) {
        return path.toAbsolutePath().normalize().startsWith(plugins);
    }

    private Path onDisk(Path path) throws IOException {
        if (!ofPlugin(path)) return path;
        Path file = path.toAbsolutePath().normalize();
        Path copy = copies.get(file);
        if (copy == null) {
            byte[] body = backend.file("/plugins/" + plugins.relativize(file).toString().replace('\\', '/'));
            if (body == null) throw new NoSuchFileException(path.toString());
            copy = Files.write(Files.createTempFile("jllm-test-ui", ".js"), body);
            copies.put(file, copy);
        }
        return copy;
    }

    void close() {
        try {
            for (Path copy : copies.values()) Files.deleteIfExists(copy);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    @Override
    public Path parsePath(URI uri) {
        return disk.parsePath(uri);
    }

    @Override
    public Path parsePath(String path) {
        return disk.parsePath(path);
    }

    @Override
    public void checkAccess(Path path, Set<? extends AccessMode> modes, LinkOption... options) throws IOException {
        disk.checkAccess(onDisk(path), modes, options);
    }

    @Override
    public SeekableByteChannel newByteChannel(Path path, Set<? extends OpenOption> options, FileAttribute<?>... attributes) throws IOException {
        return disk.newByteChannel(onDisk(path), options, attributes);
    }

    @Override
    public Map<String, Object> readAttributes(Path path, String attributes, LinkOption... options) throws IOException {
        return disk.readAttributes(onDisk(path), attributes, options);
    }

    @Override
    public Path toAbsolutePath(Path path) {
        return disk.toAbsolutePath(path);
    }

    @Override
    public Path toRealPath(Path path, LinkOption... options) throws IOException {
        if (!ofPlugin(path)) return disk.toRealPath(path, options);
        onDisk(path); // fails when there is none
        return path.toAbsolutePath().normalize();
    }

    @Override
    public DirectoryStream<Path> newDirectoryStream(Path dir, DirectoryStream.Filter<? super Path> filter) throws IOException {
        return disk.newDirectoryStream(dir, filter);
    }

    @Override
    public void createDirectory(Path dir, FileAttribute<?>... attributes) {
        throw new UnsupportedOperationException();
    }

    @Override
    public void delete(Path path) {
        throw new UnsupportedOperationException();
    }
}
