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
    private final Function<String, DockerEndpoint> endpointOf;

    /**
     * @param store      records; null: a file per owner (see {@link FileBackupRecordStore})
     * @param snapshots  where the workspaces go; null: a {@link LocalSnapshotStore} on {@code <layout>/.snapshots}
     *                   with a key generated in {@code <layout>/.snapshot-key}
     * @param endpointOf the docker host of a record ({@link BackupRecord#dockerHost}), to remove the image a newer
     *                   backup replaced; null: images of replaced backups are left to the clean-up
     */
    WorkspaceBackups(Layout layout, Kind kind, Path startupDir, BackupRecordStore store, Snapshots snapshots,
                     Function<String, DockerEndpoint> endpointOf) {
        this.endpointOf = endpointOf;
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
        Optional<BackupRecord> r;
        try {
            r = store.get(p.ownerKey());
        } catch (BackupRecordStore.CorruptRecordException e) { // the snapshot is still there: start from it
            log.error("{}; the container starts from the workspace snapshot, not the image", e.getMessage());
            return null;
        }
        if (r.isEmpty() || r.get().image() == null) return null;
        return r.get().dockerHost().equals(ep.key()) && ep.imageExists(r.get().image()) ? r.get().image() : null;
    }

    /** The image repository of an owner's backups; each backup is a tag of it (see {@link #imageName}). */
    static String imageRepository(Kind kind, String ownerKey) {
        return "jllm-backup/" + kind.label() + "-" + ownerKey.replace('/', '-').toLowerCase(Locale.ROOT);
    }

    /**
     * The image of one backup: a tag per generation, so committing a backup never changes the image an older record
     * names; older images are pruned once the new record is stored ({@link #prune}).
     */
    static String imageName(Kind kind, String ownerKey, long generation) {
        return imageRepository(kind, ownerKey) + ":g" + generation;
    }

    /** The generation of a backup image ({@code repo:g<millis>}); -1 for any other tag (older than every generation). */
    static long generation(String image) {
        int i = image.lastIndexOf(":g");
        if (i < 0) return -1;
        try {
            return Long.parseLong(image.substring(i + 2));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** The record of an owner before it is replaced; null when there is none or it is unreadable (logged). */
    private BackupRecord previous(String ownerKey) {
        try {
            return store.get(ownerKey).orElse(null);
        } catch (BackupRecordStore.CorruptRecordException e) {
            log.error("{}; it is replaced, its image (if any) is left: remove the images of {} not in use",
                    e.getMessage(), imageRepository(kind, ownerKey));
            return null;
        }
    }

    /**
     * After a new record is stored: on {@code ep} the owner's images besides {@code current} are removed except the
     * {@code keep} newest ({@code cleanup.keepImages}); the images left on the host of the {@code old} record, when it
     * is another one, are removed (a container is created from an image only on the host of the record).
     */
    private void prune(DockerEndpoint ep, String ownerKey, String current, int keep, BackupRecord old) {
        String repo = imageRepository(kind, ownerKey);
        try {
            List<String> older = new ArrayList<>(ep.imageTags(repo));
            older.remove(current);
            older.sort(java.util.Comparator.comparingLong(WorkspaceBackups::generation).reversed());
            for (String image : older.subList(Math.min(Math.max(keep, 0), older.size()), older.size())) {
                ep.removeImage(image);
            }
        } catch (IOException | RuntimeException e) { // boundary: the next backup or the expiry prunes again
            log.warn("Older backup images of {} not pruned: {}", repo, e.toString());
        }
        if (old != null && old.dockerHost() != null && !old.dockerHost().equals(ep.key()) && endpointOf != null) {
            removeImages(endpointOf.apply(old.dockerHost()), repo);
        }
    }

    /** Removes every backup image of a repository on a host. */
    private static void removeImages(DockerEndpoint ep, String repo) {
        if (ep == null) return;
        try {
            for (String image : ep.imageTags(repo)) ep.removeImage(image);
        } catch (IOException | RuntimeException e) { // boundary: the lost-host clean-up removes them later
            log.warn("Backup images of {} on {} not removed: {}", repo, ep.key(), e.toString());
        }
    }

    /** A downloaded archive in a temporary file, deleted on close. */
    private record Download(int status, Path file) implements AutoCloseable {
        String text() throws IOException {
            byte[] b = Files.readAllBytes(file);
            return new String(b, 0, Math.min(b.length, 2048), java.nio.charset.StandardCharsets.UTF_8);
        }

        InputStream open() throws IOException {
            return Files.newInputStream(file);
        }

        long size() throws IOException {
            return Files.size(file);
        }

        @Override
        public void close() {
            try {
                Files.deleteIfExists(file);
            } catch (IOException e) {
                log.warn("Temporary backup file {} not deleted: {}", file, e.getMessage());
            }
        }
    }

    /**
     * The daemon's archive of the workspace, streamed to a temporary file next to the chats (never held in memory);
     * {@code cap}: most bytes read.
     */
    private Download download(DaemonClient client, long cap) throws IOException, InterruptedException {
        Path dir = Files.createDirectories(layout.location().resolve(".backup-tmp"));
        Path f = Files.createTempFile(dir, "workspace", ".zip");
        try {
            return new Download(client.download("/backup", TRANSFER_TIMEOUT, cap, f), f);
        } catch (IOException | InterruptedException | RuntimeException e) {
            Files.deleteIfExists(f);
            throw e;
        }
    }

    /** Most bytes of an archive download: the quota plus archive overhead, or the default maximum. */
    private static long cap(long quota) {
        return quota > 0 ? quota + 1024 * 1024 : HarnessConfig.Cleanup.DEFAULT_MAX_WORKSPACE_BYTES;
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
        long cap = cap(p.docker().cleanup().maxWorkspaceBytes());
        long start = System.nanoTime();
        Download r;
        try {
            r = download(client, cap);
        } catch (BoundedBody.TooLargeException e) {
            throw new IOException("the workspace of " + containerName + " is over the limit of " + cap / 1024 + " KB");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted", e);
        }
        try (r) {
            if (r.status() != 200) throw new IOException("the daemon answered " + r.status() + " " + r.text());
            return save(p, r, chatId, step, reason, start);
        }
    }

    /** Stores the archive without its host-protected entries, streamed through a second temporary file. */
    private Snapshot save(Placement p, Download zip, String chatId, long step, String reason, long startNanos)
            throws IOException {
        String owner = storageKey(p.ownerKey());
        Path filtered = Files.createTempFile(zip.file().getParent(), "filtered", ".zip");
        Snapshot s;
        try {
            try (InputStream in = zip.open(); java.io.OutputStream out = Files.newOutputStream(filtered)) {
                WorkspaceArchive.withoutHostProtected(in, out);
            }
            try (InputStream in = Files.newInputStream(filtered)) {
                s = snapshots.store().save(owner, in);
            }
        } finally {
            Files.deleteIfExists(filtered);
        }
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
            // the archive goes to a temporary file: never more than the quota (plus archive overhead), nor the default
            long cap = cap(quota);
            long start = System.nanoTime();
            Download r;
            try {
                r = download(client, cap);
            } catch (BoundedBody.TooLargeException e) {
                return new Backup(false, "Backup refused: the workspace of " + containerName + " is over the limit of "
                        + cap / 1024 + " KB.");
            }
            try (r) {
                return backup(r, containerName, ep, p, quota, start);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Backup(false, "Backup interrupted.");
        } catch (IOException | RuntimeException e) { // boundary: reported to the caller as a failed backup
            return new Backup(false, "Backup failed: " + e.getMessage());
        }
    }

    private Backup backup(Download r, String containerName, DockerEndpoint ep, Placement p, long quota, long start)
            throws IOException {
        if (r.status() != 200) return new Backup(false, "Backup failed: " + r.status() + " " + r.text());
        if (quota > 0) {
            long size;
            try (InputStream in = r.open()) {
                size = WorkspaceArchive.totalBytes(in);
            }
            if (size > quota) {
                return new Backup(false, "Backup refused: the workspace of " + containerName + " is " + size / 1024
                        + " KB, over the limit of " + quota / 1024 + " KB.");
            }
        }
        if (kind == Kind.CLI) {
            int files;
            try (InputStream in = r.open()) {
                files = WorkspaceArchive.unpack(in, startupDir);
            }
            return new Backup(true, "Backed up " + files + " file(s) from " + containerName + " into " + startupDir + ".");
        }
        String owner = p.ownerKey();
        String chatId = p.userScope() ? null : p.key();
        // a new generation (snapshot, image tag) is complete before the record names it; until then the
        // previous record and everything it names stay as they were
        Snapshot s = save(p, r, chatId, 0, "backup", start);
        long now = System.currentTimeMillis();
        BackupRecord old = previous(owner);
        // a generation never repeats, even for two backups in the same millisecond
        long generation = old == null || old.image() == null ? now : Math.max(now, generation(old.image()) + 1);
        String image = commit(ep, containerName, imageName(kind, owner, generation),
                p.docker().cleanup().maxImageBytes());
        int days = p.docker().cleanup().retentionDays();
        try {
            store.put(owner, new BackupRecord(image, s.id(), ep.key(), now,
                    days > 0 ? now + days * 86_400_000L : 0, p.userId()));
        } catch (RuntimeException e) {
            if (image != null) ep.removeImage(image);
            throw e;
        }
        prune(ep, owner, image, p.docker().cleanup().keepImages(), old);
        return new Backup(true, "Backed up " + r.size() / 1024 + " KB from " + containerName + " to snapshot "
                + s.id() + " (" + snapshots.store().backend() + ")" + (image == null ? "." : ", image " + image + "."));
    }

    /**
     * {@code docker commit} of the container; null when it failed or the image is over {@code maxImageBytes} (0 = no
     * cap): the image is then removed and the snapshot alone restores the workspace.
     */
    private String commit(DockerEndpoint ep, String containerName, String image, long maxImageBytes) {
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
        // the images of earlier backups stay: the next backup prunes them, the expiry removes them
        store.put(ownerKey, new BackupRecord(null, s.id(), dockerHost, System.currentTimeMillis(), expiresAt, userId));
        return s;
    }

    /** Deletes the snapshots, their step links, the images (every generation) and the record of an owner. */
    void expire(String ownerKey, Function<String, DockerEndpoint> endpointOf) {
        try {
            store.get(ownerKey).ifPresent(rec -> {
                if (rec.dockerHost() != null) removeImages(endpointOf.apply(rec.dockerHost()), imageRepository(kind, ownerKey));
            });
        } catch (BackupRecordStore.CorruptRecordException e) { // the rest still goes; the image is left to name
            log.error("{}; its image, if any, is not removed: remove the images of {} on the docker host",
                    e.getMessage(), imageRepository(kind, ownerKey));
        }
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
            Optional<BackupRecord> r;
            try {
                r = store.get(key);
            } catch (BackupRecordStore.CorruptRecordException e) { // never expired on a guess: an operator decides
                log.error("Expiring the backup of {} skipped: {}", key, e.getMessage());
                continue;
            }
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
                if (r.get().dockerHost() != null) removeImages(endpointOf.apply(r.get().dockerHost()), imageRepository(kind, key));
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
