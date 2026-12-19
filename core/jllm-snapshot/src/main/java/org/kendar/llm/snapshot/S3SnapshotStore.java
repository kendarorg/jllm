package org.kendar.llm.snapshot;

import java.io.IOException;
import java.time.Duration;

/**
 * Snapshots in an S3-compatible bucket (AWS, MinIO, R2, Wasabi), encrypted before they leave the node. Layout and
 * increments as {@link BlobSnapshotStore}, below {@link S3Config#prefix()}. The bucket's own encryption and versioning
 * are the operator's choice and add to this one.
 */
public final class S3SnapshotStore extends BlobSnapshotStore {

    public static final String BACKEND = "s3";

    private final S3BlobStore s3;

    public S3SnapshotStore(S3Config config, SnapshotKeys keys) {
        this(new S3BlobStore(config), keys, null);
    }

    /** @param grace how long unused content stays (null: 24 h); tests use zero */
    public S3SnapshotStore(S3Config config, SnapshotKeys keys, Duration grace) {
        this(new S3BlobStore(config), keys, grace);
    }

    private S3SnapshotStore(S3BlobStore s3, SnapshotKeys keys, Duration grace) {
        super(BACKEND, s3, keys, grace);
        this.s3 = s3;
    }

    /** Creates the bucket when it is missing (needs the permission to). */
    public S3SnapshotStore createBucketIfMissing() throws IOException {
        s3.createBucketIfMissing();
        return this;
    }
}
