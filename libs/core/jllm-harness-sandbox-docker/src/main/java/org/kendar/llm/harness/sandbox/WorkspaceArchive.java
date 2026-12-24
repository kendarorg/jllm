package org.kendar.llm.harness.sandbox;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * The zip format of the exec daemon's {@code GET /backup} and {@code POST /setup}: the workspace as regular files and
 * directories (symbolic links are skipped), plus a {@value #EXEC_MANIFEST} entry listing the executable files, because
 * a zip written by the JDK cannot carry permissions. {@code .jllm/scratchpad} and {@code .jllm/history} are never
 * packed: the scratchpad is disposable and the history stays on the host. {@link #unpack} skips everything under
 * {@code .jllm/} and {@code .git/}: a container cannot write host configuration back.
 */
public final class WorkspaceArchive {

    static final String EXEC_MANIFEST = ".jllm-exec";
    private static final List<String> EXCLUDED = List.of(".jllm/scratchpad", ".jllm/history");
    /** Never written to the host: configuration the host reads or executes ({@code .jllm/**}, {@code .git/**}). */
    private static final List<String> HOST_PROTECTED = List.of(".jllm", ".git");

    private WorkspaceArchive() {
    }

    static boolean excluded(String rel) {
        for (String e : EXCLUDED) if (rel.equals(e) || rel.startsWith(e + "/")) return true;
        return false;
    }

    /**
     * True for {@code .jllm/**} and {@code .git/**}: content that comes back to the host must not carry them. The first
     * component is compared as a case-insensitive file system (macOS, Windows) and Windows (trailing dots and spaces,
     * {@code :stream} suffixes) would resolve it: {@code .GIT/config} and {@code .git./config} are {@code .git} there.
     */
    static boolean hostProtected(String rel) {
        String first = rel.split("/", 2)[0];
        int colon = first.indexOf(':');
        if (colon >= 0) first = first.substring(0, colon);
        int end = first.length();
        while (end > 0 && (first.charAt(end - 1) == '.' || first.charAt(end - 1) == ' ')) end--;
        return HOST_PROTECTED.contains(first.substring(0, end).toLowerCase(java.util.Locale.ROOT));
    }

    /** An archive with no entry. */
    static byte[] empty() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        new ZipOutputStream(bytes).close();
        return bytes.toByteArray();
    }

    /**
     * {@code zip} without the entries under {@code .jllm/} and {@code .git/} (the executables manifest is trimmed),
     * streamed: nothing is held in memory. Both streams are closed.
     */
    public static void withoutHostProtected(InputStream zip, OutputStream filtered) throws IOException {
        try (ZipInputStream in = new ZipInputStream(zip);
             ZipOutputStream out = new ZipOutputStream(filtered)) {
            for (ZipEntry e; (e = in.getNextEntry()) != null; ) {
                String name = e.getName();
                if (name.equals(EXEC_MANIFEST)) {
                    List<String> keep = new ArrayList<>();
                    for (String l : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                        if (!l.isBlank() && !hostProtected(l.strip())) keep.add(l.strip());
                    }
                    out.putNextEntry(new ZipEntry(EXEC_MANIFEST));
                    out.write(String.join("\n", keep).getBytes(StandardCharsets.UTF_8));
                    out.closeEntry();
                } else if (!hostProtected(name.replaceAll("/$", ""))) {
                    out.putNextEntry(new ZipEntry(name));
                    in.transferTo(out);
                    out.closeEntry();
                }
            }
        }
    }

    /** {@link #withoutHostProtected(InputStream, OutputStream)} of an archive in memory (scope migration). */
    public static byte[] withoutHostProtected(byte[] zipBytes) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        withoutHostProtected(new ByteArrayInputStream(zipBytes), bytes);
        return bytes.toByteArray();
    }

    /**
     * The archive with every entry moved under {@code prefix} ({@code <chatId>/}): a chat-scope workspace becomes the
     * {@code /workspace/<chatId>} directory of a user-scope one.
     */
    public static byte[] prefixed(byte[] zipBytes, String prefix) throws IOException {
        checkPrefix(prefix);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        List<String> execs = new ArrayList<>();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zipBytes));
             ZipOutputStream out = new ZipOutputStream(bytes)) {
            out.putNextEntry(new ZipEntry(prefix));
            out.closeEntry();
            for (ZipEntry e; (e = in.getNextEntry()) != null; ) {
                if (e.getName().equals(EXEC_MANIFEST)) {
                    for (String l : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                        if (!l.isBlank()) execs.add(prefix + l.strip());
                    }
                    continue;
                }
                out.putNextEntry(new ZipEntry(prefix + e.getName()));
                in.transferTo(out);
                out.closeEntry();
            }
            writeManifest(out, execs);
        }
        return bytes.toByteArray();
    }

    /**
     * The entries under {@code prefix} ({@code <chatId>/}) with it removed: the {@code /workspace/<chatId>} directory
     * of a user-scope workspace becomes the workspace of a chat-scope one. Null when nothing is under the prefix.
     */
    public static byte[] subtree(byte[] zipBytes, String prefix) throws IOException {
        checkPrefix(prefix);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        List<String> execs = new ArrayList<>();
        boolean any = false;
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zipBytes));
             ZipOutputStream out = new ZipOutputStream(bytes)) {
            for (ZipEntry e; (e = in.getNextEntry()) != null; ) {
                String name = e.getName();
                if (name.equals(EXEC_MANIFEST)) {
                    for (String l : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                        if (l.strip().startsWith(prefix)) execs.add(l.strip().substring(prefix.length()));
                    }
                    continue;
                }
                if (!name.startsWith(prefix) || name.length() == prefix.length()) continue;
                any = true;
                out.putNextEntry(new ZipEntry(name.substring(prefix.length())));
                in.transferTo(out);
                out.closeEntry();
            }
            writeManifest(out, execs);
        }
        return any ? bytes.toByteArray() : null;
    }

    /** The union of two archives; an entry of {@code over} replaces the one of {@code base} (null {@code base}: {@code over}). */
    public static byte[] merge(byte[] base, byte[] over) throws IOException {
        if (base == null) return over;
        Set<String> names = new HashSet<>();
        List<String> execs = new ArrayList<>();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(over))) {
            for (ZipEntry e; (e = in.getNextEntry()) != null; ) {
                if (e.getName().equals(EXEC_MANIFEST)) {
                    for (String l : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                        if (!l.isBlank()) execs.add(l.strip());
                    }
                } else {
                    names.add(e.getName());
                }
            }
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream out = new ZipOutputStream(bytes)) {
            for (byte[] src : List.of(base, over)) {
                try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(src))) {
                    for (ZipEntry e; (e = in.getNextEntry()) != null; ) {
                        String name = e.getName();
                        if (name.equals(EXEC_MANIFEST)) {
                            if (src == base) {
                                for (String l : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                                    if (!l.isBlank() && !names.contains(l.strip())) execs.add(l.strip());
                                }
                            }
                            continue;
                        }
                        if (src == base && names.contains(name)) continue;
                        if (src == over && !names.remove(name)) continue; // the same name twice
                        out.putNextEntry(new ZipEntry(name));
                        in.transferTo(out);
                        out.closeEntry();
                    }
                }
            }
            writeManifest(out, execs);
        }
        return bytes.toByteArray();
    }

    private static void writeManifest(ZipOutputStream out, List<String> execs) throws IOException {
        out.putNextEntry(new ZipEntry(EXEC_MANIFEST));
        out.write(String.join("\n", execs).getBytes(StandardCharsets.UTF_8));
        out.closeEntry();
    }

    private static void checkPrefix(String prefix) {
        if (prefix == null || !prefix.matches("[A-Za-z0-9._-]{1,64}/") || prefix.contains("..")) {
            throw new IllegalArgumentException("Invalid archive prefix " + prefix);
        }
    }

    /** True when {@code dir} holds anything worth uploading (more than the harness's own excluded data). */
    public static boolean hasContent(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) return false;
        boolean[] any = {false};
        Files.walkFileTree(dir, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes a) {
                String rel = rel(dir, d);
                if (rel.isEmpty()) return FileVisitResult.CONTINUE;
                return excluded(rel) || Links.isLink(d, a) ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path f, BasicFileAttributes a) {
                if (a.isRegularFile() && !excluded(rel(dir, f))) {
                    any[0] = true;
                    return FileVisitResult.TERMINATE;
                }
                return FileVisitResult.CONTINUE;
            }
        });
        return any[0];
    }

    /** Total uncompressed size of the files in a zip made by {@link #pack} or the daemon's backup. */
    public static long totalBytes(InputStream zip) throws IOException {
        long total = 0;
        byte[] buf = new byte[64 * 1024];
        try (ZipInputStream z = new ZipInputStream(zip)) {
            while (z.getNextEntry() != null) {
                int n;
                while ((n = z.read(buf)) > 0) total += n;
            }
        }
        return total;
    }

    /** Zips {@code dir}. */
    public static byte[] pack(Path dir) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        List<String> execs = new ArrayList<>();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            Files.walkFileTree(dir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes a) throws IOException {
                    String rel = rel(dir, d);
                    if (rel.isEmpty()) return FileVisitResult.CONTINUE;
                    if (excluded(rel) || Links.isLink(d, a)) return FileVisitResult.SKIP_SUBTREE; // junctions too
                    zip.putNextEntry(new ZipEntry(rel + "/"));
                    zip.closeEntry();
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path f, BasicFileAttributes a) throws IOException {
                    String rel = rel(dir, f);
                    if (!a.isRegularFile() || excluded(rel)) return FileVisitResult.CONTINUE; // links and devices
                    zip.putNextEntry(new ZipEntry(rel));
                    Files.copy(f, zip);
                    zip.closeEntry();
                    if (Files.isExecutable(f) && posix(f)) execs.add(rel);
                    return FileVisitResult.CONTINUE;
                }
            });
            zip.putNextEntry(new ZipEntry(EXEC_MANIFEST));
            zip.write(String.join("\n", execs).getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
        return bytes.toByteArray();
    }

    /** Prefix of the staging directory {@link #unpack} extracts into, inside the destination. */
    static final String STAGING_PREFIX = ".jllm-unpack-";

    /**
     * Unpacks a zip made by {@link #pack} or by the daemon into {@code dir}, overwriting; returns the file count. The
     * whole archive is first extracted into a staging directory inside {@code dir} and every destination path is
     * checked; only then are the files moved in place. A bad or truncated archive, an entry escaping {@code dir} or a
     * link in the way leaves {@code dir} as it was; only a failure of the final moves (disk, permissions) can leave
     * part of the files replaced.
     */
    public static int unpack(InputStream zipStream, Path dir) throws IOException {
        Path root = dir.toAbsolutePath().normalize();
        Files.createDirectories(root);
        Path staging = Files.createTempDirectory(root, STAGING_PREFIX);
        try {
            Set<String> execs = new HashSet<>();
            Set<String> dirs = new java.util.LinkedHashSet<>();
            Set<String> files = new java.util.LinkedHashSet<>(); // a repeated entry counts once, the last one wins
            try (ZipInputStream zip = new ZipInputStream(zipStream)) {
                for (ZipEntry e; (e = zip.getNextEntry()) != null; ) {
                    String name = e.getName();
                    if (name.equals(EXEC_MANIFEST)) {
                        for (String l : new String(zip.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                            if (!l.isBlank()) execs.add(l.strip());
                        }
                        continue;
                    }
                    Path target;
                    try {
                        target = root.resolve(name).normalize();
                    } catch (InvalidPathException ex) { // a name this file system cannot hold
                        throw new IOException("Refusing archive entry " + name + ": " + ex.getMessage());
                    }
                    if (name.startsWith("/") || !target.startsWith(root)) {
                        throw new IOException("Refusing archive entry " + name);
                    }
                    if (target.equals(root)) continue; // "./": the destination itself
                    String rel = rel(root, target);
                    // what the host reads or executes as configuration is never taken from a container
                    if (hostProtected(rel) || rel.startsWith(STAGING_PREFIX)) continue;
                    Path staged = staging.resolve(rel);
                    if (e.isDirectory()) {
                        Files.createDirectories(staged);
                        dirs.add(rel);
                        continue;
                    }
                    Files.createDirectories(staged.getParent());
                    Files.copy(zip, staged, StandardCopyOption.REPLACE_EXISTING);
                    files.remove(rel);
                    files.add(rel);
                }
            }
            // every destination directory is checked before anything is moved: a link or a file in the way refuses
            for (String d : dirs) checkDirs(root, root.resolve(d), d);
            for (String f : files) {
                checkDirs(root, root.resolve(f).getParent(), f);
                if (Files.isDirectory(root.resolve(f), LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Refusing archive entry " + f + ": it is a directory here");
                }
            }
            for (String d : dirs) makeDirs(root, root.resolve(d), d);
            for (String f : files) {
                Path target = root.resolve(f);
                makeDirs(root, target.getParent(), f);
                if (Links.isLink(target)) Files.delete(target); // replace the link itself, never write through it
                move(staging.resolve(f), target);
            }
            for (String f : files) {
                if (execs.contains(f)) setExecutable(root.resolve(f));
            }
            return files.size();
        } finally {
            deleteTree(staging);
        }
    }

    /** Refuses {@code dir} (under {@code root}) when an existing component is a link or not a directory. */
    private static void checkDirs(Path root, Path dir, String entry) throws IOException {
        Path p = root;
        for (Path part : root.relativize(dir)) {
            if (part.toString().isEmpty()) continue;
            p = p.resolve(part);
            if (Links.isLink(p)) throw new IOException("Refusing archive entry " + entry + ": " + p + " is a link");
            if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return;
            if (!Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Refusing archive entry " + entry + ": " + p + " is not a directory");
            }
        }
    }

    /** Moves a staged file in place (same file system): the target is replaced, never followed. */
    private static void move(Path staged, Path target) throws IOException {
        try {
            Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(staged, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void deleteTree(Path dir) {
        try (var s = Files.walk(dir)) {
            for (Path p : s.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        } catch (IOException | UncheckedIOException ignored) {
            // best effort: a leftover staging directory holds only a copy
        }
    }

    /**
     * Creates {@code dir} (under {@code root}) one component at a time, refusing the entry when an existing component
     * is a symbolic link or a junction: following it would write outside the root (e.g. {@code shared -> ../other}).
     */
    private static void makeDirs(Path root, Path dir, String entry) throws IOException {
        Path p = root;
        for (Path part : root.relativize(dir)) {
            if (part.toString().isEmpty()) continue;
            p = p.resolve(part);
            if (Links.isLink(p)) throw new IOException("Refusing archive entry " + entry + ": " + p + " is a link");
            if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectory(p);
            } else if (!Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Refusing archive entry " + entry + ": " + p + " is not a directory");
            }
        }
    }

    private static boolean posix(Path f) {
        return f.getFileSystem().supportedFileAttributeViews().contains("posix");
    }

    private static void setExecutable(Path f) throws IOException {
        if (!posix(f)) return;
        Set<PosixFilePermission> p = new HashSet<>(Files.getPosixFilePermissions(f, LinkOption.NOFOLLOW_LINKS));
        p.add(PosixFilePermission.OWNER_EXECUTE);
        p.add(PosixFilePermission.GROUP_EXECUTE);
        p.add(PosixFilePermission.OTHERS_EXECUTE);
        Files.setPosixFilePermissions(f, p);
    }

    private static String rel(Path base, Path p) {
        return base.relativize(p).toString().replace('\\', '/');
    }
}
