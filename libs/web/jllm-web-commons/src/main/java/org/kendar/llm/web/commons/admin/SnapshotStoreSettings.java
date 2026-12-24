package org.kendar.llm.web.commons.admin;

import com.fasterxml.jackson.databind.JsonNode;
import org.kendar.llm.cluster.Cluster;
import org.kendar.llm.harness.settings.SettingsSink;
import org.kendar.llm.snapshot.Snapshot;
import org.kendar.llm.snapshot.SnapshotFile;
import org.kendar.llm.snapshot.SnapshotLinks;
import org.kendar.llm.snapshot.SnapshotSettings;
import org.kendar.llm.snapshot.Snapshots;
import org.kendar.llm.snapshot.WorkspaceSnapshotStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * The workspace snapshot store an administrator chose, in the host section {@value #SECTION} of the stored settings
 * ({@link SnapshotSettings}: {@code local}, {@code s3} or {@code restic}, the retention and per-step snapshots), like
 * the model providers and the docker hosts. Absent, a local folder: {@code sandbox.backups.path}, else
 * {@code .snapshots} under the chats directory. A change takes effect at once on this node and, through the settings
 * signal, on the others; a store that cannot be opened is refused and the one in force stays. The retention runs
 * every hour on one node (the cluster leader of the job).
 * <p>
 * Every node of a cluster must reach the same store: a {@code local} folder only when every node mounts it.
 */
public final class SnapshotStoreSettings implements AutoCloseable {

    public static final String SECTION = SettingsSink.HOST_PREFIX + "snapshots";
    private static final Logger log = LoggerFactory.getLogger(SnapshotStoreSettings.class);
    private static final Duration RETENTION_EVERY = Duration.ofHours(1);

    /** What the admin panel shows: the settings in force and whether the store answers. */
    public record Status(SnapshotSettings settings, String backend, boolean ok, String error, boolean keyFromEnv) {
    }

    private final SettingsSink sink;
    private final Path defaultLocalRoot;
    private final Path keyFile;
    private final Function<String, String> env;
    private final Snapshots snapshots;
    private volatile SnapshotSettings applied;
    private volatile ScheduledExecutorService timer;

    /**
     * Opens the store of the stored section (or the default).
     *
     * @param sink             the stored settings; null: the default, not editable
     * @param chatsDir         the chats directory (default folder and generated key of a local store)
     * @param backupsPath      {@code sandbox.backups.path}; null: {@code <chatsDir>/.snapshots}
     * @param links            the step links (SQL on the web); null: in memory
     * @throws IllegalStateException when the stored store cannot be opened (a missing key or variable): the start
     *                               stops with the reason
     */
    public SnapshotStoreSettings(SettingsSink sink, Path chatsDir, String backupsPath, SnapshotLinks links,
                                 Function<String, String> env) {
        this.sink = sink;
        this.defaultLocalRoot = backupsPath == null ? chatsDir.resolve(".snapshots") : Path.of(backupsPath);
        this.keyFile = chatsDir.resolve(".snapshot-key");
        this.env = env;
        SnapshotSettings s;
        try {
            s = stored();
            this.snapshots = new Snapshots(open(s), s.policy(), links);
        } catch (IOException | RuntimeException e) {
            throw new IllegalStateException("The workspace snapshot store (settings section " + SECTION
                    + ") cannot be opened: " + e.getMessage(), e);
        }
        this.applied = s;
        if (sink != null) sink.onChange(sections -> applyStored());
    }

    public Snapshots snapshots() {
        return snapshots;
    }

    public boolean editable() {
        return sink != null;
    }

    /** The settings in force. */
    public SnapshotSettings current() {
        return applied;
    }

    private SnapshotSettings stored() {
        Optional<JsonNode> n = sink == null ? Optional.empty() : sink.get(SECTION);
        return SnapshotSettings.parse(n.orElse(null));
    }

    private WorkspaceSnapshotStore open(SnapshotSettings s) throws IOException {
        return s.open(defaultLocalRoot, keyFile, env);
    }

    /** The stored section changed (here or on another node): opens its store, keeps the old one when that fails. */
    private synchronized void applyStored() {
        SnapshotSettings s;
        try {
            s = stored();
        } catch (IllegalArgumentException e) {
            log.error("The stored snapshot settings are invalid, the store in force stays: {}", e.getMessage());
            return;
        }
        if (s.equals(applied)) return;
        try {
            snapshots.replace(open(s), s.policy());
            applied = s;
            log.info("Workspace snapshot store: {}", s.backend());
        } catch (IOException | RuntimeException e) {
            log.error("The snapshot store {} cannot be opened, the store in force stays: {}", s.backend(), e.getMessage());
        }
    }

    /**
     * Stores new settings after opening their store (so a wrong endpoint, bucket, credential or missing key is
     * refused before anything changes).
     *
     * @param copyLatest copy the newest snapshot of every owner from the store in force into the new one, so the
     *                   removed containers keep their workspaces
     * @return how many owners were copied
     * @throws IllegalArgumentException when the settings are invalid or the store cannot be opened
     */
    public synchronized int put(JsonNode json, boolean copyLatest) {
        if (sink == null) throw new IllegalStateException("No settings store: the snapshot store is not editable");
        SnapshotSettings s = SnapshotSettings.parse(json);
        WorkspaceSnapshotStore next = null;
        try {
            next = open(s);
            next.ping();
        } catch (IOException | RuntimeException e) {
            closeQuietly(next);
            throw new IllegalArgumentException("The " + s.backend() + " snapshot store cannot be used: " + e.getMessage(), e);
        }
        int copied = 0;
        if (copyLatest && !s.equals(applied)) {
            try {
                copied = copyLatest(snapshots.store(), next);
            } catch (RuntimeException e) {
                closeQuietly(next);
                throw e;
            }
        }
        snapshots.replace(next, s.policy());
        applied = s;
        sink.put(SECTION, s.toJson()); // the other nodes reload it
        return copied;
    }

    /** Copies the newest snapshot of each owner of {@code from} into {@code to}. */
    private static void closeQuietly(WorkspaceSnapshotStore store) {
        if (store == null) return;
        try {
            store.close();
        } catch (RuntimeException e) { // boundary: the store in force stays
            log.warn("Closing the rejected snapshot store failed: {}", e.toString());
        }
    }

    static int copyLatest(WorkspaceSnapshotStore from, WorkspaceSnapshotStore to) {
        int n = 0;
        try {
            for (String owner : from.owners()) {
                Optional<Snapshot> latest = from.latest(owner);
                if (latest.isEmpty()) continue;
                try (SnapshotFile f = from.restore(owner, latest.get().id()); InputStream in = f.open()) {
                    to.save(owner, in);
                    n++;
                }
            }
        } catch (IOException e) {
            throw new IllegalArgumentException("Copying the workspaces into the new store failed after " + n
                    + " owner(s): " + e.getMessage(), e);
        }
        return n;
    }

    /** The settings in force and a ping of the store. */
    public Status status() {
        String error = null;
        try {
            snapshots.store().ping();
        } catch (IOException | RuntimeException e) {
            error = e.getMessage();
        }
        String key = env.apply(SnapshotSettings.KEY_ENV);
        return new Status(applied, snapshots.store().backend(), error == null, error, key != null && !key.isBlank());
    }

    /**
     * Runs the retention every hour on the leader node of the job ({@code snapshot-retention}); the first pass a
     * minute after the start.
     */
    public SnapshotStoreSettings scheduleRetention(Cluster cluster) {
        Objects.requireNonNull(cluster);
        if (timer != null) return this;
        ScheduledExecutorService t = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread th = new Thread(r, "jllm-snapshot-retention");
            th.setDaemon(true);
            return th;
        });
        long every = RETENTION_EVERY.toMinutes();
        t.scheduleWithFixedDelay(() -> cluster.runAsLeader("snapshot-retention", RETENTION_EVERY.minusMinutes(5),
                this::retentionPass), 1, every, TimeUnit.MINUTES);
        timer = t;
        return this;
    }

    /** One pass of the retention over the store in force (logged). */
    void retentionPass() {
        try {
            var gone = snapshots.applyRetention(System.currentTimeMillis());
            if (!gone.isEmpty()) log.info("Snapshot retention deleted {} snapshot(s)", gone.size());
        } catch (IOException | RuntimeException e) { // boundary: the next pass tries again
            log.warn("Snapshot retention skipped: {}", e.getMessage());
        }
    }

    @Override
    public void close() {
        ScheduledExecutorService t = timer;
        if (t != null) t.shutdownNow();
    }
}
