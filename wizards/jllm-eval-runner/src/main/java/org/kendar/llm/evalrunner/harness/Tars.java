package org.kendar.llm.evalrunner.harness;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.archivers.tar.TarConstants;
import org.kendar.llm.evalrunner.docker.Downloads;
import org.kendar.llm.evalrunner.report.PyFmt;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

/** The tars of a task: the seed workspace, the final workspace without the harness state, its manifest, the task package. */
public final class Tars {

    static final int OWNER = 1000;
    private static final Set<String> IGNORED = Set.of("__pycache__", ".pytest_cache", ".ruff_cache");
    private static final List<String> HARNESS_STATE = List.of("workspace/.jllm", "workspace/.opencode");

    private Tars() {
    }

    private static TarArchiveOutputStream open(ByteArrayOutputStream buf) {
        TarArchiveOutputStream tar = new TarArchiveOutputStream(buf);
        tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
        tar.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX);
        return tar;
    }

    private static void dir(TarArchiveOutputStream tar, String name, int mode, int owner, Date mtime) throws IOException {
        TarArchiveEntry e = new TarArchiveEntry(name + "/", TarConstants.LF_DIR);
        e.setMode(040000 | mode);
        e.setIds(owner, owner);
        e.setModTime(mtime);
        tar.putArchiveEntry(e);
        tar.closeArchiveEntry();
    }

    private static void file(TarArchiveOutputStream tar, String name, byte[] data, int mode, int owner, Date mtime) throws IOException {
        TarArchiveEntry e = new TarArchiveEntry(name);
        e.setMode(0100000 | mode);
        e.setIds(owner, owner);
        e.setModTime(mtime);
        e.setSize(data.length);
        tar.putArchiveEntry(e);
        tar.write(data);
        tar.closeArchiveEntry();
    }

    /** The files below {@code root}, sorted component by component (as Python sorts paths). */
    private static List<Path> walk(Path root) throws IOException {
        try (Stream<Path> s = Files.walk(root)) {
            return s.filter(p -> !p.equals(root)).sorted(Comparator.comparing(p -> parts(root.relativize(p)), Tars::compareParts)).toList();
        }
    }

    private static List<String> parts(Path rel) {
        List<String> out = new ArrayList<>();
        rel.forEach(p -> out.add(p.toString()));
        return out;
    }

    private static int compareParts(List<String> a, List<String> b) {
        for (int i = 0; i < Math.min(a.size(), b.size()); i++) {
            int c = PyFmt.CODE_POINT_ORDER.compare(a.get(i), b.get(i));
            if (c != 0) {
                return c;
            }
        }
        return Integer.compare(a.size(), b.size());
    }

    private static boolean executable(Path p) throws IOException {
        PosixFileAttributeView posix = Files.getFileAttributeView(p, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (posix != null) {
            Set<PosixFilePermission> perms = posix.readAttributes().permissions();
            return perms.contains(PosixFilePermission.OWNER_EXECUTE) || perms.contains(PosixFilePermission.GROUP_EXECUTE)
                    || perms.contains(PosixFilePermission.OTHERS_EXECUTE);
        }
        // Windows: Python marks only these as executable
        String name = p.getFileName().toString().toLowerCase(Locale.ROOT);
        return name.endsWith(".exe") || name.endsWith(".bat") || name.endsWith(".cmd") || name.endsWith(".com");
    }

    /**
     * The seed workspace under {@code prefix} ({@code workspace}): plain files (mode 666, plus 111 when executable) and
     * directories (777), owned by uid/gid 1000; {@code __pycache__}, {@code .pyc} and {@code .DS_Store} left out; a
     * symlink is refused. {@code root} null: the empty folder only.
     */
    public static byte[] dirTar(Path root, String prefix) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        Date now = new Date(System.currentTimeMillis() / 1000 * 1000);
        try (TarArchiveOutputStream tar = open(buf)) {
            dir(tar, prefix, 0777, OWNER, now);
            if (root != null) {
                for (Path p : walk(root)) {
                    Path rel = root.relativize(p);
                    List<String> parts = parts(rel);
                    String name = rel.getFileName().toString();
                    if (parts.contains("__pycache__") || name.endsWith(".pyc") || ".DS_Store".equals(name)) {
                        continue;
                    }
                    if (Files.isSymbolicLink(p)) {
                        throw new IOException("symlink in task seed: " + p);
                    }
                    String entry = prefix + "/" + String.join("/", parts);
                    if (Files.isDirectory(p)) {
                        dir(tar, entry, 0777, OWNER, now);
                    } else if (Files.isRegularFile(p)) {
                        file(tar, entry, Files.readAllBytes(p), 0666 | (executable(p) ? 0111 : 0), OWNER, now);
                    }
                }
            }
            tar.finish();
        }
        return buf.toByteArray();
    }

    /**
     * The seed with the files of {@code overlay} laid over it, under {@code prefix}; a top-level
     * {@code setup_reference.py} of the overlay is left out. {@code root} may be null (no seed).
     */
    static byte[] overlayTar(Path root, Path overlay, String prefix) throws IOException {
        TreeMap<String, byte[]> entries = new TreeMap<>(PyFmt.CODE_POINT_ORDER);
        for (byte[] layer : List.of(dirTar(root, prefix), dirTar(overlay, prefix))) {
            try (TarArchiveInputStream in = new TarArchiveInputStream(new ByteArrayInputStream(layer))) {
                TarArchiveEntry e;
                while ((e = in.getNextEntry()) != null) {
                    String n = name(e);
                    if (!n.equals(prefix + "/setup_reference.py")) {
                        entries.put(n, e.isDirectory() ? null : in.readAllBytes());
                    }
                }
            }
        }
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        Date now = new Date(System.currentTimeMillis() / 1000 * 1000);
        try (TarArchiveOutputStream tar = open(buf)) {
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                if (e.getValue() == null) {
                    dir(tar, e.getKey(), 0777, OWNER, now);
                } else {
                    file(tar, e.getKey(), e.getValue(), 0666, OWNER, now);
                }
            }
            tar.finish();
        }
        return buf.toByteArray();
    }

    /** The agent's runtime folder for the grader: the plain files and folders of the archive, nothing else. */
    static byte[] plainTree(byte[] data) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        try (TarArchiveInputStream in = new TarArchiveInputStream(new ByteArrayInputStream(data));
             TarArchiveOutputStream out = open(buf)) {
            TarArchiveEntry e;
            while ((e = in.getNextEntry()) != null) {
                if (!e.isDirectory() && !regular(e)) {
                    continue;
                }
                out.putArchiveEntry(e);
                if (regular(e)) {
                    in.transferTo(out);
                }
                out.closeArchiveEntry();
            }
            out.finish();
        }
        return buf.toByteArray();
    }

    /** The task package under {@code hidden/} (directories 755, files 644, root-owned), without caches and symlinks. */
    public static byte[] hiddenTar(Path taskDir) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        Date epoch = new Date(0);
        try (TarArchiveOutputStream tar = open(buf)) {
            dir(tar, "hidden", 0755, 0, epoch);
            for (Path p : walk(taskDir)) {
                List<String> parts = parts(taskDir.relativize(p));
                if (parts.contains("__pycache__") || p.getFileName().toString().endsWith(".pyc") || Files.isSymbolicLink(p)) {
                    continue;
                }
                String entry = "hidden/" + String.join("/", parts);
                if (Files.isDirectory(p)) {
                    dir(tar, entry, 0755, 0, epoch);
                } else if (Files.isRegularFile(p)) {
                    file(tar, entry, Files.readAllBytes(p), 0644, 0, epoch);
                }
            }
            tar.finish();
        }
        return buf.toByteArray();
    }

    /** A tar of folders (755) and files (644), root-owned. */
    public static byte[] of(List<String> dirs, Map<String, byte[]> files) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        Date epoch = new Date(0);
        try (TarArchiveOutputStream tar = open(buf)) {
            for (String d : dirs) {
                dir(tar, d, 0755, 0, epoch);
            }
            for (Map.Entry<String, byte[]> f : files.entrySet()) {
                file(tar, f.getKey(), f.getValue(), 0644, 0, epoch);
            }
            tar.finish();
        }
        return buf.toByteArray();
    }

    private static String name(TarArchiveEntry e) {
        String n = e.getName();
        while (n.endsWith("/") && n.length() > 1) {
            n = n.substring(0, n.length() - 1);
        }
        return n;
    }

    /** A regular file entry (Python's {@code isreg}: normal, old normal, contiguous or sparse). */
    private static boolean regular(TarArchiveEntry e) {
        byte f = e.getLinkFlag();
        return !e.isDirectory() && (f == TarConstants.LF_NORMAL || f == TarConstants.LF_OLDNORM || f == TarConstants.LF_CONTIG
                || f == TarConstants.LF_GNUTYPE_SPARSE);
    }

    /** The final workspace without {@code .jllm/} and {@code .opencode/} (the harness state kept in the project dir). */
    public static byte[] dropHarnessState(byte[] data) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        try (TarArchiveInputStream in = new TarArchiveInputStream(new ByteArrayInputStream(data));
             TarArchiveOutputStream out = open(buf)) {
            TarArchiveEntry e;
            while ((e = in.getNextEntry()) != null) {
                String n = name(e);
                if (HARNESS_STATE.stream().anyMatch(s -> n.equals(s) || n.startsWith(s + "/"))) {
                    continue;
                }
                out.putArchiveEntry(e);
                if (regular(e)) {
                    in.transferTo(out);
                }
                out.closeArchiveEntry();
            }
            out.finish();
        }
        return buf.toByteArray();
    }

    /**
     * The manifest of the workspace in a tar (members under {@code prefix}), as upstream's {@code workspace_manifest}
     * makes it from a folder: {@code path/} directories, files with sha256 and size, symlinks with their target, anything
     * else special; cache folders and {@code .pyc} left out. Sorted by path.
     */
    public static ObjectNode manifest(byte[] data, String prefix) throws IOException {
        TreeMap<String, ObjectNode> out = new TreeMap<>(PyFmt.CODE_POINT_ORDER);
        try (TarArchiveInputStream in = new TarArchiveInputStream(new ByteArrayInputStream(data))) {
            TarArchiveEntry e;
            while ((e = in.getNextEntry()) != null) {
                List<String> parts = new ArrayList<>(List.of(name(e).split("/")));
                parts.removeIf(p -> p.isEmpty() || ".".equals(p));
                if (parts.size() < 2 || !parts.get(0).equals(prefix)) {
                    continue;
                }
                List<String> rel = parts.subList(1, parts.size());
                if (rel.stream().anyMatch(IGNORED::contains) || rel.get(rel.size() - 1).endsWith(".pyc")) {
                    continue;
                }
                String n = String.join("/", rel);
                ObjectNode v = JsonNodeFactory.instance.objectNode();
                if (e.isDirectory()) {
                    v.put("kind", "directory");
                    out.put(n + "/", v);
                } else if (regular(e)) {
                    byte[] body = in.readAllBytes();
                    v.put("kind", "file");
                    v.put("sha256", Downloads.sha256(body));
                    v.put("size", body.length);
                    out.put(n, v);
                } else if (e.isSymbolicLink()) {
                    v.put("kind", "symlink");
                    v.put("target", e.getLinkName());
                    out.put(n, v);
                } else {
                    v.put("kind", "special");
                    v.put("mode", 0);
                    out.put(n, v);
                }
            }
        }
        ObjectNode m = JsonNodeFactory.instance.objectNode();
        out.forEach(m::set);
        return m;
    }
}
