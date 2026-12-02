package org.kendar.llm.harness.sandbox;

import org.kendar.llm.harness.HarnessConfig;
import org.kendar.llm.harness.sandbox.RemoteExecSandboxExecutor.Kind;
import org.kendar.llm.harness.util.BoundedBody;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Function;

/**
 * Backups of container workspaces: the zip of the daemon's {@code GET /backup} (the tarball) and a {@code docker
 * commit} image, with a {@link BackupRecord} per owner kept in a {@link BackupRecordStore}.
 * <p>
 * Web: the tarball goes through a {@link BigFilesStorage} under the key {@code chat/<id>} or {@code user/<id>} (the id
 * made file-safe); that key is what {@link BackupRecord#tarball()} holds. It is sent to a new container as a stream.
 * The default storage is {@code <layout>/.backups}. CLI: the workspace is unpacked into the project directory (only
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

    record Upload(IoSupplier source, long size) {
    }

    private static final Duration TRANSFER_TIMEOUT = Duration.ofMinutes(10);
    private static final Logger log = LoggerFactory.getLogger(WorkspaceBackups.class);

    private final Layout layout;
    private final Kind kind;
    private final Path startupDir;
    private final BackupRecordStore store;
    private final BigFilesStorage files;

    /**
     * @param store records; null: a file per owner (see {@link FileBackupRecordStore})
     * @param files where the tarballs go; null: {@code <layout>/.backups}
     */
    WorkspaceBackups(Layout layout, Kind kind, Path startupDir, BackupRecordStore store, BigFilesStorage files) {
        this.layout = layout;
        this.kind = kind;
        this.startupDir = startupDir;
        this.store = store != null ? store : new FileBackupRecordStore(this::dir, layout.location());
        this.files = files != null ? files : new LocalBigFilesStorage(layout.location().resolve(".backups"));
    }

    BackupRecordStore store() {
        return store;
    }

    BigFilesStorage files() {
        return files;
    }

    /** Directory holding the file record of an owner key ({@code chat/<id>} or {@code user/<id>}). */
    Path dir(String ownerKey) {
        int slash = ownerKey.indexOf('/');
        String scope = ownerKey.substring(0, slash);
        String id = ownerKey.substring(slash + 1);
        if (scope.equals("user")) return layout.location().resolve(".sandbox").resolve(Placement.safe(id));
        return Layout.resolveJailed(layout.location().toString(), id).resolve(".jllm");
    }

    /** Key of the tarball of an owner key in the {@link BigFilesStorage}: {@code chat/<safe id>} or {@code user/<safe id>}. */
    static String storageKey(String ownerKey) {
        int slash = ownerKey.indexOf('/');
        return ownerKey.substring(0, slash) + "/" + Placement.safe(ownerKey.substring(slash + 1));
    }

    /** The zip to start a new container from: the project (CLI) or the last backup (web); null: none. */
    Upload initialWorkspace(Placement p, boolean remote) throws IOException {
        if (kind == Kind.CLI) {
            if (!remote || !WorkspaceArchive.hasContent(startupDir)) return null;
            byte[] zip = WorkspaceArchive.pack(startupDir);
            return new Upload(() -> new ByteArrayInputStream(zip), zip.length);
        }
        String key = recordedKey(p.ownerKey());
        return files.exists(key) ? new Upload(() -> files.open(key), files.size(key)) : null;
    }

    /** The tarball key of the owner's record, else the computed one. */
    private String recordedKey(String ownerKey) {
        return store.get(ownerKey).map(BackupRecord::tarball).filter(k -> k != null && !k.isBlank())
                .orElseGet(() -> storageKey(ownerKey));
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

    /**
     * Downloads the container's workspace into the project directory (CLI) or the owner's tarball (web) and commits an
     * image. Refused, with the container kept, when the workspace exceeds {@code cleanup.maxWorkspaceBytes}.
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
            DaemonClient.Response r;
            try {
                r = client.call("GET", "/backup", null, null, null, TRANSFER_TIMEOUT, cap);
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
            String key = storageKey(owner);
            try (InputStream zip = new ByteArrayInputStream(WorkspaceArchive.withoutHostProtected(r.body()))) {
                files.put(key, zip);
            }
            String image = commit(ep, containerName, owner, p.docker().cleanup().maxImageBytes());
            long now = System.currentTimeMillis();
            int days = p.docker().cleanup().retentionDays();
            store.put(owner, new BackupRecord(image, key, ep.key(), now,
                    days > 0 ? now + days * 86_400_000L : 0, p.userId()));
            return new Backup(true, "Backed up " + r.body().length / 1024 + " KB from " + containerName + " to " + key
                    + (image == null ? "." : " (image " + image + ")."));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Backup(false, "Backup interrupted.");
        } catch (IOException | RuntimeException e) { // boundary: reported to the caller as a failed backup
            return new Backup(false, "Backup failed: " + e.getMessage());
        }
    }

    /**
     * {@code docker commit} of the container; null when it failed or the image is over {@code maxImageBytes} (0 = no
     * cap): the image is then removed and the tarball alone restores the workspace.
     */
    private String commit(DockerEndpoint ep, String containerName, String ownerKey, long maxImageBytes) {
        String image = imageName(kind, ownerKey);
        try {
            DockerCommandRunner.Result r = ep.run("commit", containerName, image);
            if (r.exitCode() == 0) {
                long size = maxImageBytes > 0 ? ep.imageSize(image) : -1;
                if (size > maxImageBytes) {
                    ep.removeImage(image);
                    log.warn("The image of {} is {} MB, over the limit of {} MB: only the workspace zip is kept.",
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

    /** Deletes the tarball, the image and the record of an owner. */
    void expire(String ownerKey, Function<String, DockerEndpoint> endpointOf) {
        Optional<BackupRecord> r = store.get(ownerKey);
        r.ifPresent(rec -> {
            if (rec.image() != null) endpointOf.apply(rec.dockerHost()).removeImage(rec.image());
        });
        try {
            files.delete(recordedKey(ownerKey));
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        store.clear(ownerKey);
    }

    /** Expires every record whose retention is over. Returns the owner keys. */
    List<String> expireDue(long now, Function<String, DockerEndpoint> endpointOf) {
        List<String> done = new ArrayList<>();
        for (String key : store.keys()) {
            Optional<BackupRecord> r = store.get(key);
            if (r.isPresent() && r.get().expiresAt() > 0 && r.get().expiresAt() <= now) {
                expire(key, endpointOf);
                done.add(key);
            }
        }
        return done;
    }
}
