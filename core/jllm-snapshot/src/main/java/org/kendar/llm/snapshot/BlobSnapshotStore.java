package org.kendar.llm.snapshot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import javax.crypto.Mac;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * {@link WorkspaceSnapshotStore} on a {@link BlobStore}, incremental: each file of a workspace is stored once per owner,
 * compressed and encrypted, under a keyed hash of its content ({@code <owner>/b/<hash>}); a snapshot is an encrypted
 * manifest of names and hashes ({@code <owner>/s/<id>-<size>-<added>.m}), so its size and time are known from a
 * listing. A snapshot after a small change adds the changed files and a manifest.
 * <p>
 * Content no manifest uses is deleted after {@code grace} (default 24 h) from its last write; a save that reuses
 * content written more than half of {@code grace} ago writes it again, so a concurrent clean-up never removes content
 * a new snapshot needs (nodes may disagree on the time by far less than that).
 */
class BlobSnapshotStore implements WorkspaceSnapshotStore {

    static final Duration DEFAULT_GRACE = Duration.ofHours(24);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final SecureRandom RANDOM = new SecureRandom();

    private final String backend;
    private final BlobStore blobs;
    private final SnapshotKeys keys;
    private final Duration grace;

    BlobSnapshotStore(String backend, BlobStore blobs, SnapshotKeys keys, Duration grace) {
        this.backend = backend;
        this.blobs = blobs;
        this.keys = keys;
        this.grace = grace == null ? DEFAULT_GRACE : grace;
    }

    @Override
    public String backend() {
        return backend;
    }

    private static String manifests(String owner) {
        return owner + "/s/";
    }

    private static String content(String owner) {
        return owner + "/b/";
    }

    @Override
    public Snapshot save(String owner, InputStream zip) throws IOException {
        WorkspaceSnapshotStore.checkOwner(owner);
        long now = System.currentTimeMillis();
        Map<String, Long> existing = new HashMap<>();
        for (BlobStore.Blob b : blobs.list(content(owner))) {
            existing.put(b.name().substring(content(owner).length()), b.lastModified());
        }
        Set<String> written = new HashSet<>();
        long refreshBefore = now - grace.toMillis() / 2;
        ArrayNode entries = JSON.createArrayNode();
        long size = 0, added = 0;
        Mac mac = keys.nameMac();
        Path tmp = Files.createTempFile("jllm-snap", ".part");
        Path enc = Files.createTempFile("jllm-snap", ".enc");
        try {
            ZipInputStream in = new ZipInputStream(zip);
            for (ZipEntry e; (e = in.getNextEntry()) != null; ) {
                ObjectNode n = entries.addObject().put("n", e.getName());
                if (e.isDirectory()) {
                    n.put("d", true);
                    continue;
                }
                mac.reset();
                long len = 0;
                try (OutputStream out = Files.newOutputStream(tmp)) {
                    byte[] buf = new byte[64 * 1024];
                    for (int r; (r = in.read(buf)) > 0; ) {
                        mac.update(buf, 0, r);
                        out.write(buf, 0, r);
                        len += r;
                    }
                }
                String hash = HexFormat.of().formatHex(mac.doFinal());
                n.put("b", hash).put("s", len);
                size += len;
                Long seen = existing.get(hash);
                if (written.contains(hash) || (seen != null && seen >= refreshBefore)) continue;
                try (OutputStream out = new DeflaterOutputStream(SnapshotCipher.encrypt(keys, Files.newOutputStream(enc)));
                     InputStream src = Files.newInputStream(tmp)) {
                    src.transferTo(out);
                }
                blobs.put(content(owner) + hash, enc);
                written.add(hash);
                added += Files.size(enc);
            }
        } finally {
            Files.deleteIfExists(tmp);
            Files.deleteIfExists(enc);
        }
        ObjectNode manifest = JSON.createObjectNode().put("v", 1).put("owner", owner).put("createdAt", now);
        manifest.set("entries", entries);
        java.io.ByteArrayOutputStream packed = new java.io.ByteArrayOutputStream();
        try (OutputStream out = new DeflaterOutputStream(packed)) {
            JSON.writeValue(out, manifest);
        }
        byte[] m = SnapshotCipher.encryptBytes(keys, packed.toByteArray());
        added += m.length;
        String id = String.format("%013d", now) + "-" + HexFormat.of().formatHex(randomBytes());
        blobs.put(manifests(owner) + id + "-" + size + "-" + added + ".m", m);
        return new Snapshot(owner, id, now, size, added);
    }

    private static byte[] randomBytes() {
        byte[] b = new byte[4];
        RANDOM.nextBytes(b);
        return b;
    }

    /** A manifest object name parsed; null when the name is not one. */
    private static Snapshot parse(String owner, String name) {
        String file = name.substring(name.lastIndexOf('/') + 1);
        if (!file.endsWith(".m")) return null;
        String[] p = file.substring(0, file.length() - 2).split("-");
        if (p.length != 4) return null;
        try {
            return new Snapshot(owner, p[0] + "-" + p[1], Long.parseLong(p[0]), Long.parseLong(p[2]), Long.parseLong(p[3]));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private String manifestName(String owner, String id) throws IOException {
        if (id == null || !id.matches("\\d{13}-[0-9a-f]{8}")) throw new NoSuchFileException(owner + "@" + id);
        for (BlobStore.Blob b : blobs.list(manifests(owner) + id + "-")) {
            if (parse(owner, b.name()) != null) return b.name();
        }
        throw new NoSuchFileException(owner + "@" + id);
    }

    private JsonNode manifest(String name) throws IOException {
        try (InputStream in = new InflaterInputStream(SnapshotCipher.decrypt(keys, blobs.get(name)))) {
            return JSON.readTree(in);
        }
    }

    @Override
    public SnapshotFile restore(String owner, String id) throws IOException {
        WorkspaceSnapshotStore.checkOwner(owner);
        JsonNode m = manifest(manifestName(owner, id));
        SnapshotFile f = SnapshotFile.temp();
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(f.path()))) {
            for (JsonNode e : m.path("entries")) {
                out.putNextEntry(new ZipEntry(e.path("n").asText()));
                if (!e.path("d").asBoolean(false)) {
                    try (InputStream in = new InflaterInputStream(SnapshotCipher.decrypt(keys,
                            blobs.get(content(owner) + e.path("b").asText())))) {
                        long n = in.transferTo(out);
                        if (n != e.path("s").asLong()) throw new IOException("Snapshot content of " + e.path("n").asText() + " has the wrong size");
                    }
                }
                out.closeEntry();
            }
        } catch (IOException | RuntimeException e) {
            f.close();
            throw e;
        }
        return f;
    }

    @Override
    public List<Snapshot> list(String owner) throws IOException {
        WorkspaceSnapshotStore.checkOwner(owner);
        List<Snapshot> out = new ArrayList<>();
        for (BlobStore.Blob b : blobs.list(manifests(owner))) {
            Snapshot s = parse(owner, b.name());
            if (s != null) out.add(s);
        }
        out.sort(Comparator.comparing(Snapshot::id).reversed());
        return out;
    }

    @Override
    public Set<String> owners() throws IOException {
        Set<String> out = new TreeSet<>();
        for (String scope : List.of("chat", "user")) {
            for (String id : blobs.children(scope + "/")) {
                String owner = scope + "/" + id;
                try {
                    WorkspaceSnapshotStore.checkOwner(owner);
                } catch (IllegalArgumentException e) {
                    continue; // not ours
                }
                if (!list(owner).isEmpty()) out.add(owner);
            }
        }
        return out;
    }

    @Override
    public boolean delete(String owner, String id) throws IOException {
        WorkspaceSnapshotStore.checkOwner(owner);
        String name;
        try {
            name = manifestName(owner, id);
        } catch (NoSuchFileException e) {
            return false;
        }
        boolean gone = blobs.delete(name);
        collect(owner);
        return gone;
    }

    @Override
    public List<Snapshot> applyRetention(SnapshotRetention retention, long nowMillis) throws IOException {
        List<Snapshot> gone = new ArrayList<>();
        for (String owner : owners()) {
            List<Snapshot> expired = retention.expired(list(owner), nowMillis);
            for (Snapshot s : expired) {
                if (blobs.delete(manifests(owner) + s.id() + "-" + s.size() + "-" + s.added() + ".m")) gone.add(s);
            }
            if (!expired.isEmpty()) collect(owner);
        }
        return gone;
    }

    /** Deletes the content of an owner no manifest uses and not written within {@code grace}. */
    void collect(String owner) throws IOException {
        Set<String> used = new HashSet<>();
        for (BlobStore.Blob b : blobs.list(manifests(owner))) {
            if (parse(owner, b.name()) == null) continue;
            for (JsonNode e : manifest(b.name()).path("entries")) {
                if (e.has("b")) used.add(e.path("b").asText());
            }
        }
        long before = System.currentTimeMillis() - grace.toMillis();
        for (BlobStore.Blob b : blobs.list(content(owner))) {
            String hash = b.name().substring(content(owner).length());
            if (!used.contains(hash) && b.lastModified() <= before) blobs.delete(b.name());
        }
    }

    @Override
    public int deleteOwner(String owner) throws IOException {
        WorkspaceSnapshotStore.checkOwner(owner);
        int n = list(owner).size();
        for (BlobStore.Blob b : blobs.list(owner + "/")) blobs.delete(b.name());
        return n;
    }

    @Override
    public void ping() throws IOException {
        blobs.ping();
    }
}
