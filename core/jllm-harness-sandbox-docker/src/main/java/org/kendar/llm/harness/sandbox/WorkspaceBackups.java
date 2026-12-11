package org.kendar.llm.harness.sandbox;

import org.kendar.llm.harness.HarnessConfig;
import org.kendar.llm.harness.sandbox.RemoteExecSandboxExecutor.Kind;
import org.kendar.llm.harness.util.BoundedBody;
import org.kendar.llm.snapshot.LocalSnapshotStore;
import org.kendar.llm.snapshot.Snapshot;
import org.kendar.llm.snapshot.SnapshotFile;
import org.kendar.llm.snapshot.SnapshotKeys;
import org.kendar.llm.snapshot.SnapshotLink;
import org.kendar.llm.snapshot.Snapshots;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * Workspaces of containers outside the containers. Web: the zip of the daemon's {@code GET /backup} goes to the
 * workspace snapshot store ({@link Snapshots}) under the owner {@code chat/<id>} or {@code user/<id>} (the id made
 * file-safe, {@link #storageKey}); a new container starts from the owner's newest snapshot. A container that is
 * backed up and removed also gets a {@code docker commit} image, recorded with the snapshot id and the retention in a
 * {@link BackupRecord} ({@link BackupRecordStore}). CLI: the workspace is unpacked into the project directory (only
 * when the docker daemon is remote; otherwise the project is mounted and there is nothing to back up).
 */
final class WorkspaceBackups {

    /** What a backup did; {@code ok} false when the container's files may not be safe on the host. */
    record Backup(boolean ok, String message) {
    }

    /** A workspace zip to send to a container: opened once per attempt; {@code size} is its length in bytes. */
    interface IoSupplier {
        InputStream open() throws IOException;
    }

    /** The zip to send and what to release once it was sent (the restored temporary file). */
    record Upload(IoSupplier source, long size, AutoCloseable release) implements AutoCloseable {
        @Override
        public void close() {
            if (release == null) return;
            try {
                release.close();
            } catch (Exception e) { // boundary: a temporary file left behind is not an error of the upload
                log.debug("Releasing the uploaded workspace failed: {}", e.toString());
            }
        }
    }

    private static final Duration TRANSFER_TIMEOUT = Duration.ofMinutes(10);
    private static final Logger log = LoggerFactory.getLogger(WorkspaceBackups.class);

    private final Layout layout;
    private final Kind kind;
    private final Path startupDir;
    private final BackupRecordStore store;
    private final Snapshots snapshots;

    /**
     * @param store     records; null: a file per owner (see {@link FileBackupRecordStore})
     * @param snapshots where the workspaces go; null: a {@link LocalSnapshotStore} on {@code <layout>/.snapshots}
     *                  with a key generated in {@code <layout>/.snapshot-key}
     */
    WorkspaceBackups(Layout layout, Kind kind, Path startupDir, BackupRecordStore store, Snapshots snapshots) {
        this.layout = layout;
        this.kind = kind;
        this.startupDir = startupDir;
        this.store = store != null ? store : new FileBackupRecordStore(this::dir, layout.location());
        this.snapshots = snapshots != null ? snapshots : defaultSnapshots(layout.location());
    }

    /** A local snapshot store in {@code <base>/.snapshots}, its key in {@code <base>/.snapshot-key}. */
    static Snapshots defaultSnapshots(Path base) {
        try {
            return new Snapshots(new LocalSnapshotStore(base.resolve(".snapshots"),
                    SnapshotKeys.loadOrCreate(base.resolve(".snapshot-key"))), null, null);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot set up the snapshot key in " + base, e);
        }
    }

    BackupRecordStore store() {
        return store;
    }

    Snapshots snapshots() {
        return snapshots;
    }

    /** Directory holding the file record of an owner key ({@code chat/<id>} or {@code user/<id>}). */
    Path dir(String ownerKey) {
        int slash = ownerKey.indexOf('/');
        String scope = ownerKey.substring(0, slash);
        String id = ownerKey.substring(slash + 1);
        if (scope.equals("user")) return layout.location().resolve(".sandbox").resolve(Placement.safe(id));
        return Layout.resolveJailed(layout.location().toString(), id).resolve(".jllm");
    }

    /** The snapshot owner of an owner key: {@code chat/<safe id>} or {@code user/<safe id>}. */
    static String storageKey(String ownerKey) {
        int slash = ownerKey.indexOf('/');
        return ownerKey.substring(0, slash) + "/" + Placement.safe(ownerKey.substring(slash + 1));
    }

    /** The newest snapshot of an owner key; empty when none. */
    Optional<Snapshot> latest(String ownerKey) throws IOException {
        return snapshots.store().latest(storageKey(ownerKey));
    }

    /** The newest workspace of an owner as a zip file (closed by the caller); null when it has none. */
    SnapshotFile restoreLatest(String ownerKey) throws IOException {
        Optional<Snapshot> s = latest(ownerKey);
        return s.isEmpty() ? null : snapshots.store().restore(storageKey(ownerKey), s.get().id());
    }

    /** The zip to start a new container from: the project (CLI) or the newest snapshot (web); null: none. */
    Upload initialWorkspace(Placement p, boolean remote) throws IOException {
        if (kind == Kind.CLI) {
            if (!remote || !WorkspaceArchive.hasContent(startupDir)) return null;
            byte[] zip = WorkspaceArchive.pack(startupDir);
            return new Upload(() -> new ByteArrayInputStream(zip), zip.length, null);
        }
        SnapshotFile f = restoreLatest(p.ownerKey());
        return f == null ? null : new Upload(f::open, f.size(), f);
    }

    /** The committed image to create the container from: only when it was made on this docker host and still exists. */
    String usableImage(Placement p, DockerEndpoint ep) {
        if (kind != Kind.WEB) return null;
        Optional<BackupRecord> r = store.get(p.ownerKey());
        if (r.isEmpty() || r.get().image() == null) return null;
        return r.get().dockerHost().equals(ep.key()) && ep.imageExists(r.get().image()) ? r.get().image() : null;
    }

    static String imageName(Kind kind, String ownerKey) {
        return "jllm-backup/" + kind.label() + "-" + ownerKey.replace('/', '-').toLowerCase(Locale.ROOT);
    }

    /** The daemon's archive of the workspace; {@code cap}: most bytes read. */
    private static DaemonClient.Response download(DaemonClient client, long cap) throws IOException, InterruptedException {
        return client.call("GET", "/backup", null, null, null, TRANSFER_TIMEOUT, cap);
    }

    /**
     * Saves the workspace of a container as a snapshot of its owner, without image or record: the per-step snapshots.
     * Over {@code cleanup.maxWorkspaceBytes} (or the default maximum) it is refused.
     *
     * @return the snapshot
     * @throws IOException when the container or the store failed
     */
    Snapshot snapshot(DaemonClient client, String containerName, Placement p, String chatId, long step, String reason)
            throws IOException {
        long quota = p.docker().cleanup().maxWorkspaceBytes();
        long cap = quota > 0 ? Math.min(quota, Integer.MAX_VALUE - 1024 * 1024L) + 1024 * 1024
                : HarnessConfig.Cleanup.DEFAULT_MAX_WORKSPACE_BYTES;
        long start = System.nanoTime();
        DaemonClient.Response r;
        try {
            r = download(client, cap);
        } catch (BoundedBody.TooLargeException e) {
            throw new IOException("the workspace of " + containerName + " is over the limit of " + cap / 1024 + " KB");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted", e);
        }
        if (r.status() != 200) throw new IOException("the daemon answered " + r.status() + " " + r.text());
        return save(p, r.body(), chatId, step, reason, start);
    }

    private Snapshot save(Placement p, byte[] zip, String chatId, long step, String reason, long startNanos)
            throws IOException {
        String owner = storageKey(p.ownerKey());
        Snapshot s = snapshots.store().save(owner, new ByteArrayInputStream(WorkspaceArchive.withoutHostProtected(zip)));
        long ms = (System.nanoTime() - startNanos) / 1_000_000;
        if (chatId != null) {
            snapshots.links().record(new SnapshotLink(chatId, step, reason, owner, s.id(), snapshots.store().backend(),
                    s.createdAt(), s.size(), s.added(), ms));
        }
        return s;
    }

    /**
     * Downloads the container's workspace into the project directory (CLI) or a snapshot of its owner (web) and
     * commits an image. Refused, with the container kept, when the workspace exceeds {@code cleanup.maxWorkspaceBytes}.
     */
    Backup backup(DaemonClient client, String containerName, DockerEndpoint ep, Placement p) {
        return backup(client, containerName, ep, p, true);
    }

    /**
     * @param enforceQuota false (scope migration): a workspace over {@code cleanup.maxWorkspaceBytes} is backed up anyway,
     *                     up to the default maximum, and the caller flags it
     */
    Backup backup(DaemonClient client, String containerName, DockerEndpoint ep, Placement p, boolean enforceQuota) {
        try {
            long quota = enforceQuota ? p.docker().cleanup().maxWorkspaceBytes() : 0;
            // the archive is read into memory: never more than the quota (plus archive overhead), nor than the default
            long cap = quota > 0 ? Math.min(quota, Integer.MAX_VALUE - 1024 * 1024L) + 1024 * 1024
                    : HarnessConfig.Cleanup.DEFAULT_MAX_WORKSPACE_BYTES;
            long start = System.nanoTime();
            DaemonClient.Response r;
            try {
                r = download(client, cap);
            } catch (BoundedBody.TooLargeException e) {
                return new Backup(false, "Backup refused: the workspace of " + containerName + " is over the limit of "
                        + cap / 1024 + " KB.");
            }
            if (r.status() != 200) return new Backup(false, "Backup failed: " + r.status() + " " + r.text());
            if (quota > 0) {
                long size = WorkspaceArchive.totalBytes(r.body());
                if (size > quota) {
                    return new Backup(false, "Backup refused: the workspace of " + containerName + " is " + size / 1024
                            + " KB, over the limit of " + quota / 1024 + " KB.");
                }
            }
            if (kind == Kind.CLI) {
                int files = WorkspaceArchive.unpack(r.body(), startupDir);
                return new Backup(true, "Backed up " + files + " file(s) from " + containerName + " into " + startupDir + ".");
            }
            String owner = p.ownerKey();
            String chatId = p.userScope() ? null : p.key();
            Snapshot s = save(p, r.body(), chatId, 0, "backup", start);
            String image = commit(ep, containerName, owner, p.docker().cleanup().maxImageBytes());
            long now = System.currentTimeMillis();
            int days = p.docker().cleanup().retentionDays();
            store.put(owner, new BackupRecord(image, s.id(), ep.key(), now,
                    days > 0 ? now + days * 86_400_000L : 0, p.userId()));
            return new Backup(true, "Backed up " + r.body().length / 1024 + " KB from " + containerName + " to snapshot "
                    + s.id() + " (" + snapshots.store().backend() + ")" + (image == null ? "." : ", image " + image + "."));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Backup(false, "Backup interrupted.");
        } catch (IOException | RuntimeException e) { // boundary: reported to the caller as a failed backup
            return new Backup(false, "Backup failed: " + e.getMessage());
        }
    }

    /**
     * {@code docker commit} of the container; null when it failed or the image is over {@code maxImageBytes} (0 = no
     * cap): the image is then removed and the snapshot alone restores the workspace.
     */
    private String commit(DockerEndpoint ep, String containerName, String ownerKey, long maxImageBytes) {
        String image = imageName(kind, ownerKey);
        try {
            DockerCommandRunner.Result r = ep.run("commit", containerName, image);
            if (r.exitCode() == 0) {
                long size = maxImageBytes > 0 ? ep.imageSize(image) : -1;
                if (size > maxImageBytes) {
                    ep.removeImage(image);
                    log.warn("The image of {} is {} MB, over the limit of {} MB: only the workspace snapshot is kept.",
                            containerName, size >> 20, maxImageBytes >> 20);
                    return null;
                }
                return image;
            }
            log.warn("docker commit of {} failed: {}", containerName, r.stderr().strip());
        } catch (IOException e) {
            log.warn("docker commit of {} failed: {}", containerName, e.getMessage());
        }
        return null;
    }

    /**
     * Stores a workspace zip as the newest snapshot of an owner key, with a record without image (restore from an
     * archive, scope migration).
     */
    Snapshot importWorkspace(String ownerKey, InputStream zip, String dockerHost, long expiresAt, String userId)
            throws IOException {
        Snapshot s = snapshots.store().save(storageKey(ownerKey), zip);
        store.put(ownerKey, new BackupRecord(null, s.id(), dockerHost, System.currentTimeMillis(), expiresAt, userId));
        return s;
    }

    /** Deletes the snapshots, their step links, the image and the record of an owner. */
    void expire(String ownerKey, Function<String, DockerEndpoint> endpointOf) {
        store.get(ownerKey).ifPresent(rec -> {
            if (rec.image() != null) endpointOf.apply(rec.dockerHost()).removeImage(rec.image());
        });
        String owner = storageKey(ownerKey);
        try {
            snapshots.store().deleteOwner(owner);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        snapshots.links().deleteOwner(owner);
        store.clear(ownerKey);
    }

    /**
     * Deletes every snapshot of an owner key and their step links, whether or not a backup record names them (the
     * per-step snapshots have none). Returns the number of snapshots deleted.
     */
    int forgetSnapshots(String ownerKey) {
        String owner = storageKey(ownerKey);
        int n;
        try {
            n = snapshots.store().deleteOwner(owner);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot delete the snapshots of " + owner + ": " + e.getMessage(), e);
        }
        snapshots.links().deleteOwner(owner);
        return n;
    }

    /**
     * Expires every record whose retention is over: the image and the record go; the snapshots go too unless the
     * owner was used since the backup (a newer snapshot exists): those are left to the snapshot retention. Returns
     * the owner keys.
     */
    List<String> expireDue(long now, Function<String, DockerEndpoint> endpointOf) {
        List<String> done = new ArrayList<>();
        for (String key : store.keys()) {
            Optional<BackupRecord> r = store.get(key);
            if (r.isEmpty() || r.get().expiresAt() <= 0 || r.get().expiresAt() > now) continue;
            Optional<Snapshot> newest;
            try {
                newest = latest(key);
            } catch (IOException e) { // the store does not answer: the next sweep tries again
                log.warn("Expiring the backup of {} skipped: {}", key, e.getMessage());
                continue;
            }
            if (newest.isPresent() && r.get().snapshot() != null && !newest.get().id().equals(r.get().snapshot())
                    && newest.get().createdAt() > r.get().createdAt()) {
                if (r.get().image() != null) endpointOf.apply(r.get().dockerHost()).removeImage(r.get().image());
                store.clear(key);
            } else {
                expire(key, endpointOf);
            }
            done.add(key);
        }
        return done;
    }

    /**
     * Moves the workspace tarballs of the former storage ({@code <dir>/chat/<id>.bin}, {@code <dir>/user/<id>.bin})
     * into the snapshot store, one snapshot each, and deletes them. Returns the owners moved.
     */
    List<String> importTarballs(Path dir) {
        List<String> moved = new ArrayList<>();
        for (String scope : List.of("chat", "user")) {
            Path d = dir.resolve(scope);
            if (!Files.isDirectory(d)) continue;
            List<Path> files;
            try (Stream<Path> s = Files.list(d)) {
                files = s.filter(f -> f.getFileName().toString().endsWith(".bin") && Files.isRegularFile(f)).toList();
            } catch (IOException e) {
                log.warn("Cannot list the former workspace tarballs in {}: {}", d, e.getMessage());
                continue;
            }
            for (Path f : files) {
                String name = f.getFileName().toString();
                String owner = scope + "/" + name.substring(0, name.length() - 4);
                try (InputStream in = Files.newInputStream(f)) {
                    snapshots.store().save(owner, in);
                } catch (IOException | RuntimeException e) { // boundary: one bad tarball does not stop the others
                    log.warn("Cannot move the workspace tarball {} into the snapshot store: {}", f, e.getMessage());
                    continue;
                }
                try {
                    Files.delete(f);
                } catch (IOException e) {
                    log.warn("Moved {} into the snapshot store but cannot delete it: {}", f, e.getMessage());
                }
                moved.add(owner);
            }
        }
        if (!moved.isEmpty()) log.info("Moved {} workspace tarball(s) from {} into the snapshot store", moved.size(), dir);
        return moved;
    }
}
