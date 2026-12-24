package org.kendar.llm.web.backup;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * The backup file: one zip with fixed entry names and a {@code manifest.json} with a SHA-256 per entry. Entry names
 * are checked on write and on read (no {@code ..}, no absolute path, no drive letter, no backslash, no control
 * character, no empty segment): a hostile archive cannot name a file outside what the restore decides.
 */
final class Archive {

    /** Version of the layout; an archive of another version is refused. */
    static final int FORMAT = 1;
    static final String MANIFEST = "manifest.json";
    static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private Archive() {
    }

    /** @throws IllegalArgumentException for a name that is not a plain relative path */
    static String checkName(String name) {
        if (name == null || name.isEmpty() || name.length() > 1024 || name.startsWith("/") || name.contains("\\")
                || name.contains(":") || name.endsWith("/")) {
            throw new IllegalArgumentException("Unsafe entry name: " + name);
        }
        for (int i = 0; i < name.length(); i++) {
            if (name.charAt(i) < 0x20) throw new IllegalArgumentException("Unsafe entry name: " + name);
        }
        for (String seg : name.split("/", -1)) {
            if (seg.isEmpty() || seg.equals(".") || seg.equals("..")) throw new IllegalArgumentException("Unsafe entry name: " + name);
        }
        return name;
    }

    static MessageDigest sha() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Writes the entries, hashing them as they stream; the manifest is added by {@link #finish}. */
    static final class Writer implements Closeable {
        private final ZipOutputStream zip;
        private final Map<String, String> sums = new LinkedHashMap<>();
        private final Set<String> names = new TreeSet<>();
        private long filesBytes;

        Writer(OutputStream out) {
            this.zip = new ZipOutputStream(out);
        }

        void json(String name, Object value) throws IOException {
            bytes(name, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(value));
        }

        void bytes(String name, byte[] data) throws IOException {
            start(name);
            zip.write(data);
            sums.put(name, HexFormat.of().formatHex(sha().digest(data)));
            zip.closeEntry();
        }

        /** Streams {@code in} (not closed) as the entry; returns its size. */
        long stream(String name, InputStream in) throws IOException {
            start(name);
            MessageDigest d = sha();
            byte[] buf = new byte[64 * 1024];
            long n = 0;
            for (int r = in.read(buf); r >= 0; r = in.read(buf)) {
                zip.write(buf, 0, r);
                d.update(buf, 0, r);
                n += r;
            }
            sums.put(name, HexFormat.of().formatHex(d.digest()));
            zip.closeEntry();
            if (name.startsWith("files/")) filesBytes += n;
            return n;
        }

        void file(String name, Path file) throws IOException {
            try (InputStream in = Files.newInputStream(file)) {
                stream(name, in);
            }
        }

        private void start(String name) throws IOException {
            checkName(name);
            if (name.equals(MANIFEST)) throw new IllegalArgumentException("Reserved entry name: " + name);
            if (!names.add(name)) throw new IllegalArgumentException("Duplicate entry: " + name);
            zip.putNextEntry(new ZipEntry(name));
        }

        boolean has(String name) {
            return names.contains(name);
        }

        /** Writes the manifest (last) and closes the zip. */
        void finish(String createdAt, String createdBy, String appVersion, String storeKind, List<String> sections,
                    Map<String, Integer> counts) throws IOException {
            BackupManifest m = new BackupManifest(FORMAT, createdAt, createdBy, appVersion, storeKind, List.copyOf(sections),
                    Map.copyOf(counts), filesBytes, Map.copyOf(sums));
            zip.putNextEntry(new ZipEntry(MANIFEST));
            zip.write(MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(m));
            zip.closeEntry();
            zip.finish();
            zip.flush();
        }

        @Override
        public void close() throws IOException {
            zip.close();
        }
    }

    /** Reads an archive file; {@link #open} has checked the names and the manifest, {@link #verify} the checksums. */
    static final class Reader implements Closeable {
        private final ZipFile zip;
        private final BackupManifest manifest;
        private final Path file;

        private Reader(Path file, ZipFile zip, BackupManifest manifest) {
            this.file = file;
            this.zip = zip;
            this.manifest = manifest;
        }

        /** @throws IOException when the file is not a readable archive of this format */
        static Reader open(Path file) throws IOException {
            ZipFile z;
            try {
                z = new ZipFile(file.toFile());
            } catch (java.util.zip.ZipException e) {
                throw new IOException("Not a backup archive: " + e.getMessage(), e);
            }
            try {
                Enumeration<? extends ZipEntry> en = z.entries();
                Set<String> seen = new TreeSet<>();
                while (en.hasMoreElements()) {
                    ZipEntry e = en.nextElement();
                    try {
                        checkName(e.getName());
                    } catch (IllegalArgumentException ex) {
                        throw new IOException(ex.getMessage(), ex);
                    }
                    if (e.isDirectory() || !seen.add(e.getName())) throw new IOException("Unexpected entry: " + e.getName());
                }
                ZipEntry me = z.getEntry(MANIFEST);
                if (me == null) throw new IOException("Not a backup archive: no manifest.json");
                BackupManifest m;
                try (InputStream in = z.getInputStream(me)) {
                    m = MAPPER.readValue(in.readNBytes(4 * 1024 * 1024), BackupManifest.class);
                }
                if (m.formatVersion() != FORMAT) {
                    throw new IOException("Unsupported archive format " + m.formatVersion() + " (this server reads " + FORMAT + ")");
                }
                return new Reader(file, z, m);
            } catch (IOException | RuntimeException e) {
                z.close();
                throw e instanceof IOException io ? io : new IOException("Not a backup archive: " + e.getMessage(), e);
            }
        }

        BackupManifest manifest() {
            return manifest;
        }

        Path file() {
            return file;
        }

        /** Checks every entry against the manifest: same set, same SHA-256. @throws IOException on the first mismatch */
        void verify() throws IOException {
            Set<String> actual = new TreeSet<>(names());
            if (!actual.equals(new TreeSet<>(manifest.sha256().keySet()))) {
                Set<String> extra = new TreeSet<>(actual);
                extra.removeAll(manifest.sha256().keySet());
                Set<String> missing = new TreeSet<>(manifest.sha256().keySet());
                missing.removeAll(actual);
                throw new IOException("The entries do not match the manifest (extra " + extra + ", missing " + missing + ")");
            }
            for (var e : manifest.sha256().entrySet()) {
                MessageDigest d = sha();
                try (InputStream in = open(e.getKey())) {
                    byte[] buf = new byte[64 * 1024];
                    for (int r = in.read(buf); r >= 0; r = in.read(buf)) d.update(buf, 0, r);
                } catch (java.util.zip.ZipException ex) {
                    throw new IOException("Corrupt entry " + e.getKey() + ": " + ex.getMessage(), ex);
                }
                if (!HexFormat.of().formatHex(d.digest()).equalsIgnoreCase(e.getValue())) {
                    throw new IOException("Checksum mismatch in " + e.getKey());
                }
            }
        }

        /** Every entry but the manifest. */
        List<String> names() {
            List<String> out = new ArrayList<>();
            Enumeration<? extends ZipEntry> en = zip.entries();
            while (en.hasMoreElements()) {
                String n = en.nextElement().getName();
                if (!n.equals(MANIFEST)) out.add(n);
            }
            return out;
        }

        List<String> names(String prefix) {
            return names().stream().filter(n -> n.startsWith(prefix)).sorted().toList();
        }

        boolean has(String name) {
            return !name.equals(MANIFEST) && zip.getEntry(name) != null;
        }

        boolean hasPrefix(String prefix) {
            return !names(prefix).isEmpty();
        }

        long size(String name) {
            ZipEntry e = zip.getEntry(name);
            return e == null ? 0 : Math.max(0, e.getSize());
        }

        /** Sum of the uncompressed sizes of the entries below {@code prefix}. */
        long totalSize(String prefix) {
            long n = 0;
            for (String name : names(prefix)) n += size(name);
            return n;
        }

        InputStream open(String name) throws IOException {
            ZipEntry e = zip.getEntry(name);
            if (e == null || name.equals(MANIFEST)) throw new java.nio.file.NoSuchFileException(name);
            return zip.getInputStream(e);
        }

        byte[] bytes(String name) throws IOException {
            try (InputStream in = open(name)) {
                return in.readAllBytes();
            }
        }

        JsonNode json(String name) throws IOException {
            return MAPPER.readTree(bytes(name));
        }

        <T> T json(String name, Class<T> type) throws IOException {
            return MAPPER.readValue(bytes(name), type);
        }

        @Override
        public void close() throws IOException {
            zip.close();
        }
    }
}
