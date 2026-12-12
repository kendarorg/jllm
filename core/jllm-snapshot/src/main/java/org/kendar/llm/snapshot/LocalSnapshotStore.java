package org.kendar.llm.snapshot;

import java.nio.file.Path;
import java.time.Duration;

/**
 * Snapshots in a folder ({@code jllm.snapshots.local.path}): tests and one machine, or a folder every node mounts
 * (NFS, SMB). Layout and increments as {@link BlobSnapshotStore}: {@code <root>/<owner>/s/...} manifests and
 * {@code <root>/<owner>/b/...} content, all encrypted.
 */
public final class LocalSnapshotStore extends BlobSnapshotStore {

    public static final String BACKEND = "local";

    public LocalSnapshotStore(Path root, SnapshotKeys keys) {
        this(root, keys, null);
    }

    /** @param grace how long unused content stays (null: 24 h); tests use zero */
    public LocalSnapshotStore(Path root, SnapshotKeys keys, Duration grace) {
        super(BACKEND, new LocalBlobStore(root), keys, grace);
    }
}
