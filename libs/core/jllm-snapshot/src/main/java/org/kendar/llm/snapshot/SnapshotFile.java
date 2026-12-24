package org.kendar.llm.snapshot;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/** A restored workspace zip in a temporary file; {@link #close()} deletes it. It can be opened more than once. */
public final class SnapshotFile implements AutoCloseable {

    private final Path file;

    public SnapshotFile(Path file) {
        this.file = file;
    }

    /** A new empty temporary file. */
    public static SnapshotFile temp() throws IOException {
        return new SnapshotFile(Files.createTempFile("jllm-snapshot", ".zip"));
    }

    public Path path() {
        return file;
    }

    public long size() throws IOException {
        return Files.size(file);
    }

    public InputStream open() throws IOException {
        return Files.newInputStream(file);
    }

    public byte[] readAllBytes() throws IOException {
        return Files.readAllBytes(file);
    }

    @Override
    public void close() {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            file.toFile().deleteOnExit();
        }
    }
}
