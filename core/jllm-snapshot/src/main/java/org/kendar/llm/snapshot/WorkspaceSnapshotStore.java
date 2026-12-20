package org.kendar.llm.snapshot;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Where the workspaces of sandbox containers are kept when no container holds them: a snapshot is the zip the
 * in-container daemon gives ({@code GET /backup}), stored per owner ({@code chat/<id>} or {@code user/<id>}).
 * Snapshots are encrypted inside the store with a key the operator controls ({@link SnapshotKeys}); nothing readable
 * leaves the node. The store holds files only: which conversation step a snapshot belongs to is recorded elsewhere
 * (SQL). Every node of a cluster reaches the same snapshots, so no node keeps workspace files another node needs.
 * <p>
 * Implementations: {@link LocalSnapshotStore} (a folder; tests and one machine), {@link S3SnapshotStore}
 * (S3-compatible object storage) and {@link ResticSnapshotStore} (a restic repository). The first two store each file
 * of a workspace once per owner (named by a keyed hash of its content), so a snapshot taken after a small change adds
 * only the changed files; restic deduplicates by itself.
 */
public interface WorkspaceSnapshotStore extends AutoCloseable {

    /** {@code local}, {@code s3} or {@code restic}. */
    String backend();

    /**
     * Stores the zip read from {@code zip} (to its end, not closed) as a new snapshot of {@code owner}.
     *
     * @throws IllegalArgumentException for an owner key that is not {@code chat/<id>} or {@code user/<id>}
     * @throws java.util.zip.ZipException when the stream is not a zip
     */
    Snapshot save(String owner, InputStream zip) throws IOException;

    /**
     * The workspace of a snapshot as a zip in a temporary file, deleted when the result is closed.
     *
     * @throws java.nio.file.NoSuchFileException when the owner has no such snapshot
     */
    SnapshotFile restore(String owner, String id) throws IOException;

    /** The snapshots of an owner, the newest first. */
    List<Snapshot> list(String owner) throws IOException;

    /** The newest snapshot of an owner. */
    default Optional<Snapshot> latest(String owner) throws IOException {
        List<Snapshot> all = list(owner);
        return all.isEmpty() ? Optional.empty() : Optional.of(all.get(0));
    }

    /** Every owner that has at least one snapshot. */
    Set<String> owners() throws IOException;

    /** Deletes one snapshot; true when it existed. Content no other snapshot uses goes too (at once or later). */
    boolean delete(String owner, String id) throws IOException;

    /** Deletes every snapshot of an owner and all their content. Returns the number of snapshots deleted. */
    int deleteOwner(String owner) throws IOException;

    /**
     * Applies the retention to every owner: deletes what {@link SnapshotRetention#expired} selects (never an owner's
     * newest snapshot). Returns the snapshots deleted.
     */
    default List<Snapshot> applyRetention(SnapshotRetention retention, long nowMillis) throws IOException {
        List<Snapshot> gone = new java.util.ArrayList<>();
        for (String owner : owners()) {
            for (Snapshot s : retention.expired(list(owner), nowMillis)) {
                if (delete(owner, s.id())) gone.add(s);
            }
        }
        return gone;
    }

    /** Checks that the store answers (readiness). @throws IOException when it does not */
    void ping() throws IOException;

    @Override
    default void close() {
    }

    /** Throws unless the owner key is {@code chat/<id>} or {@code user/<id>}, the id of letters, digits, {@code . _ -}. */
    static String checkOwner(String owner) {
        if (owner == null || !owner.matches("(chat|user)/[A-Za-z0-9._-]{1,128}") || owner.contains("..")
                || owner.endsWith("/.")) {
            throw new IllegalArgumentException("Invalid snapshot owner: " + owner);
        }
        return owner;
    }

    /** Copies a stream to its end into a file (helper of the implementations). */
    static long copy(InputStream in, java.nio.file.Path to) throws IOException {
        return java.nio.file.Files.copy(in, to, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }
}
