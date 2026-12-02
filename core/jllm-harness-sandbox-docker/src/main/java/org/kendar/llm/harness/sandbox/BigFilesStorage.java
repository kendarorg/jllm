package org.kendar.llm.harness.sandbox;

import java.io.IOException;
import java.io.InputStream;

/**
 * Where big files that outlive a container are kept: the workspace tarballs of the sandbox. Keyed by an opaque string
 * such as {@code chat/<id>} or {@code user/<id>}; the implementation decides what a key becomes (a path, an object
 * name). {@link LocalBigFilesStorage} wraps one directory; an S3 or other store plugs in without touching the sandbox.
 * Content always travels as a stream, never as one array.
 */
public interface BigFilesStorage {

    /**
     * Stores the whole stream under {@code key}, replacing what was there. All or nothing: a failure while reading or
     * writing leaves the previous content, and no partial file, visible. The stream is read to its end, not closed.
     *
     * @return bytes stored
     * @throws IllegalArgumentException for a key the storage refuses (empty, path-like)
     */
    long put(String key, InputStream in) throws IOException;

    /** The content, to be closed by the caller. @throws java.nio.file.NoSuchFileException when there is none */
    InputStream open(String key) throws IOException;

    boolean exists(String key);

    /** Size in bytes. @throws java.nio.file.NoSuchFileException when there is none */
    long size(String key) throws IOException;

    /** Removes the content; true when there was some. */
    boolean delete(String key) throws IOException;
}
