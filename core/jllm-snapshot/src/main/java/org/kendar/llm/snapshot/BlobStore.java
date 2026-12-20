package org.kendar.llm.snapshot;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.List;

/**
 * Flat object storage under names made of {@code /}-separated segments ({@link LocalBlobStore},
 * {@link S3BlobStore}). Content is opaque (already encrypted). A write is all or nothing.
 */
interface BlobStore {

    /** An object: its name, size and last change (epoch millis). */
    record Blob(String name, long size, long lastModified) {
    }

    /** Stores the file under {@code name}, replacing what was there. */
    void put(String name, Path file) throws IOException;

    /** Stores bytes under {@code name}. */
    void put(String name, byte[] content) throws IOException;

    /** @throws java.nio.file.NoSuchFileException when there is none */
    InputStream get(String name) throws IOException;

    /** Every object whose name starts with {@code prefix}. */
    List<Blob> list(String prefix) throws IOException;

    /**
     * The distinct next segments below {@code prefix} (which ends with {@code /}): for {@code chat/}, the ids that
     * have at least one object.
     */
    List<String> children(String prefix) throws IOException;

    /** True when there was an object. */
    boolean delete(String name) throws IOException;

    /** @throws IOException when the storage does not answer */
    void ping() throws IOException;
}
