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

    /** True for {@code .jllm/**} and {@code .git/**}: content that comes back to the host must not carry them. */
    static boolean hostProtected(String rel) {
        for (String e : HOST_PROTECTED) if (rel.equals(e) || rel.startsWith(e + "/")) return true;
        return false;
    }

    /** An archive with no entry. */
    static byte[] empty() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        new ZipOutputStream(bytes).close();
        return bytes.toByteArray();
    }

    /** {@code zip} without the entries under {@code .jllm/} and {@code .git/} (the executables manifest is trimmed). */
    public static byte[] withoutHostProtected(byte[] zipBytes) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zipBytes));
             ZipOutputStream out = new ZipOutputStream(bytes)) {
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
    public static long totalBytes(byte[] zipBytes) throws IOException {
        long total = 0;
        byte[] buf = new byte[64 * 1024];
        try (ZipInputStream z = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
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

    /** Unpacks a zip made by {@link #pack} or by the daemon into {@code dir}, overwriting; returns the file count. */
    public static int unpack(byte[] zipBytes, Path dir) throws IOException {
        Path root = dir.toAbsolutePath().normalize();
        Files.createDirectories(root);
        Set<String> execs = new HashSet<>();
        List<String> written = new ArrayList<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            for (ZipEntry e; (e = zip.getNextEntry()) != null; ) {
                String name = e.getName();
                if (name.equals(EXEC_MANIFEST)) {
                    for (String l : new String(zip.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                        if (!l.isBlank()) execs.add(l.strip());
                    }
                    continue;
                }
                Path target = root.resolve(name).normalize();
                if (name.startsWith("/") || !target.startsWith(root)) {
                    throw new IOException("Refusing archive entry " + name);
                }
                // what the host reads or executes as configuration is never taken from a container
                if (hostProtected(name.replaceAll("/$", ""))) continue;
                if (e.isDirectory()) {
                    makeDirs(root, target, name);
                    continue;
                }
                makeDirs(root, target.getParent(), name);
                if (Links.isLink(target)) Files.delete(target); // replace the link itself, never write through it
                copy(zip, target);
                written.add(name);
            }
        }
        for (String name : written) {
            if (execs.contains(name)) setExecutable(root.resolve(name));
        }
        return written.size();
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

    /** Writes to a temp file next to the target, then moves it in place: the target is replaced, never followed. */
    private static void copy(InputStream in, Path target) throws IOException {
        Path tmp = Files.createTempFile(target.getParent(), ".jllm-unpack", ".tmp");
        try {
            Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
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
