package org.kendar.llm.harness.sandbox;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The after-the-fact protection of what makes the host execute code or change its configuration: {@code .git/config},
 * {@code .git/hooks/**}, the same of the submodules ({@code .git/modules/*&#47;{config,hooks}}) and {@code .jllm/**}
 * (without {@code scratchpad}, {@code history} and {@code checkpoints}, which the program writes itself). A snapshot
 * is taken before a command runs in a container; afterwards {@link #restore} puts back whatever changed (changed or
 * deleted files, files and directories that appeared) and reports it. Symbolic links are never followed.
 */
public final class ProjectGuard {

    private static final Set<String> RUNTIME = Set.of(".jllm/scratchpad", ".jllm/history", ".jllm/checkpoints");

    private record Entry(char type, byte[] data, String target) {
        boolean same(Entry o) {
            return o != null && type == o.type && Arrays.equals(data, o.data)
                    && java.util.Objects.equals(target, o.target);
        }
    }

    private final Path root;
    private final List<String> roots;
    private final Map<String, Entry> before;

    private ProjectGuard(Path root, List<String> roots, Map<String, Entry> before) {
        this.root = root;
        this.roots = roots;
        this.before = before;
    }

    /** The protected paths of a project, relative and with {@code /}: files and directories (walked in full). */
    public static List<String> protectedRoots(Path project) {
        List<String> r = new ArrayList<>();
        Path p = project.toAbsolutePath().normalize();
        if (Files.isDirectory(p.resolve(".git"), LinkOption.NOFOLLOW_LINKS)) {
            r.add(".git/config");
            r.add(".git/hooks");
            for (String gd : ProjectMounts.submoduleGitDirs(p)) {
                r.add(gd + "/config");
                r.add(gd + "/hooks");
            }
        }
        r.add(".jllm");
        return r;
    }

    /** A protected path could not be read: the snapshot would be incomplete, so nothing may run. */
    public static final class IncompleteSnapshotException extends IOException {
        IncompleteSnapshotException(List<String> unreadable) {
            super("protected project files could not be read: " + String.join(", ", unreadable));
        }
    }

    /**
     * What {@link #restore} did.
     *
     * @param changed  the relative paths put back (restored, or removed when they are new)
     * @param failures what could not be compared or put back (unreadable, not removed, not restored); when not
     *                 empty the protected files may still hold what the command left there
     */
    public record Restored(List<String> changed, List<String> failures) {
        public Restored {
            changed = List.copyOf(changed);
            failures = List.copyOf(failures);
        }

        /** True when every protected path was compared and is as it was. */
        public boolean complete() {
            return failures.isEmpty();
        }
    }

    private record Scan(Map<String, Entry> entries, List<String> unreadable) {
    }

    /**
     * Records the protected content of {@code project} as it is now.
     *
     * @throws IncompleteSnapshotException when a protected path cannot be read: a later {@link #restore} could not
     *                                     tell what the command changed from what was never seen
     */
    public static ProjectGuard snapshot(Path project) throws IncompleteSnapshotException {
        Path p = project.toAbsolutePath().normalize();
        List<String> roots = protectedRoots(p);
        Scan s = scan(p, roots);
        if (!s.unreadable().isEmpty()) throw new IncompleteSnapshotException(s.unreadable());
        return new ProjectGuard(p, roots, s.entries());
    }

    /**
     * Compares with the snapshot and puts back what differs. The snapshot is complete, so whatever is seen now and
     * was not there is new; what cannot be read now is reported in {@link Restored#failures}, never ignored.
     */
    public Restored restore() {
        Scan s = scan(root, roots);
        Map<String, Entry> now = s.entries();
        List<String> changed = new ArrayList<>();
        List<String> failures = new ArrayList<>();
        for (String u : s.unreadable()) failures.add(u + " (unreadable)");
        List<String> extra = new ArrayList<>();
        for (String k : now.keySet()) if (!before.containsKey(k)) extra.add(k);
        extra.sort(Collections.reverseOrder()); // children before their directory
        for (String k : extra) {
            try {
                Files.deleteIfExists(root.resolve(k));
                changed.add(k);
            } catch (IOException e) {
                failures.add(k + " (not removed: " + e.getMessage() + ")");
            }
        }
        for (var e : before.entrySet()) {
            String k = e.getKey();
            if (e.getValue().same(now.get(k))) continue;
            try {
                put(k, e.getValue(), now.get(k));
                changed.add(k);
            } catch (IOException ex) {
                failures.add(k + " (not restored: " + ex.getMessage() + ")");
            }
        }
        return new Restored(changed, failures);
    }

    private void put(String rel, Entry want, Entry have) throws IOException {
        Path f = root.resolve(rel);
        if (have != null && have.type != want.type) Files.delete(f);
        switch (want.type) {
            case 'D' -> {
                if (!Files.isDirectory(f, LinkOption.NOFOLLOW_LINKS)) Files.createDirectories(f);
            }
            case 'L' -> {
                Files.deleteIfExists(f);
                Files.createSymbolicLink(f, Path.of(want.target));
            }
            default -> {
                if (f.getParent() != null) Files.createDirectories(f.getParent());
                Files.write(f, want.data);
            }
        }
    }

    /** The protected entries; every path that could not be read (a file, a directory that cannot be listed) is named. */
    private static Scan scan(Path root, List<String> roots) {
        Map<String, Entry> out = new LinkedHashMap<>();
        List<String> unreadable = new ArrayList<>();
        for (String r : roots) {
            Path start = root.resolve(r);
            if (!Files.exists(start, LinkOption.NOFOLLOW_LINKS)) {
                // missing, or a parent that cannot be searched: only the latter is a failure
                if (Files.notExists(start, LinkOption.NOFOLLOW_LINKS)) continue;
                unreadable.add(r);
                continue;
            }
            try {
                Files.walkFileTree(start, Set.of(), Integer.MAX_VALUE, new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes a) {
                        String rel = rel(root, d);
                        if (RUNTIME.contains(rel)) return FileVisitResult.SKIP_SUBTREE;
                        out.put(rel, new Entry('D', null, null));
                        return a.isSymbolicLink() || a.isOther() ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFile(Path f, BasicFileAttributes a) {
                        String rel = rel(root, f);
                        try {
                            if (a.isSymbolicLink()) out.put(rel, new Entry('L', null, String.valueOf(Files.readSymbolicLink(f))));
                            else if (a.isRegularFile()) out.put(rel, new Entry('F', Files.readAllBytes(f), null));
                        } catch (IOException e) {
                            unreadable.add(rel);
                        }
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFileFailed(Path f, IOException e) {
                        unreadable.add(rel(root, f));
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult postVisitDirectory(Path d, IOException e) {
                        if (e != null) unreadable.add(rel(root, d));
                        return FileVisitResult.CONTINUE;
                    }
                });
            } catch (IOException e) {
                unreadable.add(r);
            }
        }
        return new Scan(out, unreadable);
    }

    private static String rel(Path root, Path p) {
        return root.relativize(p).toString().replace('\\', '/');
    }
}
