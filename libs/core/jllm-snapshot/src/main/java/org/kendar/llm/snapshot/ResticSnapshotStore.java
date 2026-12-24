package org.kendar.llm.snapshot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.CRC32;
import java.util.zip.CheckedOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Snapshots in a restic repository (a folder, S3, SFTP, a REST server, rclone...): restic encrypts, deduplicates and
 * stores incrementally. The repository password is derived from the operator's snapshot key
 * ({@link SnapshotKeys#resticPassword()}); the repository location and the credentials of its backend come from the
 * settings. A snapshot is the workspace zip given on restic's standard input, rewritten without compression and
 * without times so unchanged files deduplicate; it is tagged {@code jllm} and {@code o:<owner>}. {@link #delete}
 * forgets a snapshot; its data goes at the next prune ({@link #applyRetention}, {@link #deleteOwner}).
 */
public final class ResticSnapshotStore implements WorkspaceSnapshotStore {

    public static final String BACKEND = "restic";
    private static final String FILE = "workspace.zip";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final String repository;
    private final Map<String, String> env;
    private final ResticRunner runner;

    /**
     * @param repository the restic repository ({@code /srv/restic}, {@code s3:https://host/bucket/path},
     *                   {@code rest:https://host/}...)
     * @param env        more environment for restic (backend credentials such as {@code AWS_ACCESS_KEY_ID})
     */
    public ResticSnapshotStore(String repository, Map<String, String> env, SnapshotKeys keys, ResticRunner runner) {
        if (repository == null || repository.isBlank()) throw new IllegalArgumentException("restic repository missing");
        this.repository = repository.strip();
        this.runner = runner;
        Map<String, String> e = new HashMap<>(env == null ? Map.of() : env);
        e.put("RESTIC_REPOSITORY", this.repository);
        e.put("RESTIC_PASSWORD", keys.resticPassword());
        this.env = Map.copyOf(e);
    }

    @Override
    public String backend() {
        return BACKEND;
    }

    /** Creates the repository when it does not exist yet. */
    public ResticSnapshotStore initIfMissing() throws IOException {
        if (run(List.of("cat", "config"), null, null).exitCode() == 0) return this;
        ResticRunner.Result r = run(List.of("init"), null, null);
        if (r.exitCode() != 0 && run(List.of("cat", "config"), null, null).exitCode() != 0) {
            if (r.stderr().contains("already exists")) {
                throw new IOException("The restic repository " + repository + " exists but does not open with the "
                        + "snapshot key (" + SnapshotSettings.KEY_ENV + "): it was made with another key");
            }
            throw new IOException("restic init failed: " + r.stderr());
        }
        // an exit code alone is not proof: a transport that drops the output (a proxy closing the stream early) can
        // report success for an init that never finished
        if (run(List.of("cat", "config"), null, null).exitCode() != 0) {
            throw new IOException("restic init of " + repository + " reported success but the repository does not "
                    + "open: the command did not complete (check the transport of the restic command)");
        }
        return this;
    }

    private ResticRunner.Result run(List<String> args, InputStream in, OutputStream out) throws IOException {
        return runner.run(args, env, in, out);
    }

    private byte[] runOk(String what, List<String> args, InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ResticRunner.Result r = run(args, in, out);
        if (r.exitCode() != 0) throw new IOException("restic " + what + " failed (" + r.exitCode() + "): " + r.stderr());
        return out.toByteArray();
    }

    private static String tag(String owner) {
        return "o:" + owner;
    }

    @Override
    public Snapshot save(String owner, InputStream zip) throws IOException {
        WorkspaceSnapshotStore.checkOwner(owner);
        try (SnapshotFile plain = SnapshotFile.temp(); SnapshotFile entry = SnapshotFile.temp()) {
            long size = 0;
            // STORED entries: the bytes of a file are copied as they are. Deflate, even at level 0, puts block headers
            // where its buffers happen to end, which differs between two saves and defeats the deduplication.
            try (ZipInputStream in = new ZipInputStream(zip);
                 ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(plain.path()))) {
                for (ZipEntry e; (e = in.getNextEntry()) != null; ) {
                    CRC32 crc = new CRC32();
                    long len = 0;
                    if (!e.isDirectory()) {
                        try (OutputStream o = new CheckedOutputStream(Files.newOutputStream(entry.path()), crc)) {
                            len = in.transferTo(o);
                        }
                    }
                    ZipEntry n = new ZipEntry(e.getName());
                    n.setTime(0);
                    n.setMethod(ZipEntry.STORED);
                    n.setSize(len);
                    n.setCompressedSize(len);
                    n.setCrc(crc.getValue());
                    out.putNextEntry(n);
                    if (!e.isDirectory()) {
                        try (InputStream c = Files.newInputStream(entry.path())) {
                            c.transferTo(out);
                        }
                    }
                    out.closeEntry();
                    size += len;
                }
            }
            long now = System.currentTimeMillis();
            byte[] json;
            try (InputStream in = plain.open()) {
                json = runOk("backup", List.of("backup", "--stdin", "--stdin-filename", FILE, "--host", "jllm",
                        "--tag", "jllm", "--tag", tag(owner), "--json", "--retry-lock", "2m"), in);
            }
            JsonNode summary = null;
            for (String line : new String(json, StandardCharsets.UTF_8).split("\n")) {
                if (line.isBlank()) continue;
                try {
                    JsonNode n = JSON.readTree(line);
                    if ("summary".equals(n.path("message_type").asText())) summary = n;
                } catch (IOException e) {
                    // a status line that is not JSON
                }
            }
            if (summary == null || summary.path("snapshot_id").asText().isEmpty()) {
                throw new IOException("restic backup gave no snapshot id");
            }
            return new Snapshot(owner, summary.path("snapshot_id").asText(), now, size,
                    summary.path("data_added").asLong(0));
        }
    }

    private List<JsonNode> snapshots(String tag) throws IOException {
        byte[] json = runOk("snapshots", List.of("snapshots", "--json", "--tag", tag, "--no-lock"), null);
        List<JsonNode> out = new ArrayList<>();
        JsonNode arr = JSON.readTree(new ByteArrayInputStream(json));
        if (arr != null) arr.forEach(out::add);
        return out;
    }

    private static Snapshot toSnapshot(String owner, JsonNode n) {
        long t = OffsetDateTime.parse(n.path("time").asText()).toInstant().toEpochMilli();
        JsonNode s = n.path("summary");
        return new Snapshot(owner, n.path("id").asText(), t, s.path("total_bytes_processed").asLong(0),
                s.path("data_added").asLong(0));
    }

    @Override
    public List<Snapshot> list(String owner) throws IOException {
        WorkspaceSnapshotStore.checkOwner(owner);
        List<Snapshot> out = new ArrayList<>();
        for (JsonNode n : snapshots(tag(owner))) out.add(toSnapshot(owner, n));
        out.sort(Comparator.comparingLong(Snapshot::createdAt).thenComparing(Snapshot::id).reversed());
        return out;
    }

    private void requireOwn(String owner, String id) throws IOException {
        if (id == null || !id.matches("[0-9a-f]{8,64}") || list(owner).stream().noneMatch(s -> s.id().equals(id))) {
            throw new NoSuchFileException(owner + "@" + id);
        }
    }

    @Override
    public SnapshotFile restore(String owner, String id) throws IOException {
        WorkspaceSnapshotStore.checkOwner(owner);
        requireOwn(owner, id);
        SnapshotFile f = SnapshotFile.temp();
        try (OutputStream out = Files.newOutputStream(f.path())) {
            ResticRunner.Result r = run(List.of("dump", "--no-lock", id, "/" + FILE), null, out);
            if (r.exitCode() != 0) throw new IOException("restic dump failed (" + r.exitCode() + "): " + r.stderr());
        } catch (IOException | RuntimeException e) {
            f.close();
            throw e;
        }
        return f;
    }

    @Override
    public Set<String> owners() throws IOException {
        Set<String> out = new TreeSet<>();
        for (JsonNode n : snapshots("jllm")) {
            for (JsonNode t : n.path("tags")) {
                String s = t.asText();
                if (s.startsWith("o:")) out.add(s.substring(2));
            }
        }
        return out;
    }

    @Override
    public boolean delete(String owner, String id) throws IOException {
        WorkspaceSnapshotStore.checkOwner(owner);
        try {
            requireOwn(owner, id);
        } catch (NoSuchFileException e) {
            return false;
        }
        runOk("forget", List.of("forget", "--retry-lock", "2m", id), null);
        return true;
    }

    @Override
    public int deleteOwner(String owner) throws IOException {
        WorkspaceSnapshotStore.checkOwner(owner);
        List<Snapshot> all = list(owner);
        if (all.isEmpty()) return 0;
        List<String> args = new ArrayList<>(List.of("forget", "--retry-lock", "2m"));
        all.forEach(s -> args.add(s.id()));
        runOk("forget", args, null);
        prune();
        return all.size();
    }

    @Override
    public List<Snapshot> applyRetention(SnapshotRetention retention, long nowMillis) throws IOException {
        List<Snapshot> gone = new ArrayList<>();
        for (String owner : owners()) {
            List<Snapshot> expired = retention.expired(list(owner), nowMillis);
            if (expired.isEmpty()) continue;
            List<String> args = new ArrayList<>(List.of("forget", "--retry-lock", "2m"));
            expired.forEach(s -> args.add(s.id()));
            runOk("forget", args, null);
            gone.addAll(expired);
        }
        if (!gone.isEmpty()) prune();
        return gone;
    }

    private void prune() throws IOException {
        runOk("prune", List.of("prune", "--retry-lock", "2m"), null);
    }

    @Override
    public void ping() throws IOException {
        runOk("cat config", List.of("cat", "config", "--no-lock"), null);
    }
}
