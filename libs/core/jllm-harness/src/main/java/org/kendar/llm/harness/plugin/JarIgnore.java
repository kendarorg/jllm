package org.kendar.llm.harness.plugin;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * The {@code .jarignore} file of a plugin directory: one jar name (without version) per line; a listed jar is skipped
 * before any class loader is created, so none of its code runs. Blank lines and lines starting with {@code #} are
 * ignored. The file is only read.
 */
public final class JarIgnore {
    public static final String FILE = ".jarignore";
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(JarIgnore.class);

    private JarIgnore() {
    }

    /** The entries of {@code dir/.jarignore}; empty when missing or unreadable (the latter is logged as a warning). */
    public static Set<String> read(Path dir) {
        Set<String> out = new LinkedHashSet<>();
        Path file = dir.resolve(FILE);
        if (!Files.isRegularFile(file)) return out;
        try {
            for (String line : Files.readAllLines(file)) {
                String t = line.trim();
                if (!t.isEmpty() && !t.startsWith("#")) out.add(t);
            }
        } catch (IOException | RuntimeException e) {
            log.warn("Cannot read {}: {}; nothing ignored", file, e.toString());
            return new LinkedHashSet<>();
        }
        return out;
    }

    /** {@code jllm-foo-2.3.1.jar} gives {@code jllm-foo}: the file name minus {@code .jar} minus a {@code -<digit>...} suffix. */
    public static String name(Path jar) {
        String n = jar.getFileName().toString();
        if (n.endsWith(".jar")) n = n.substring(0, n.length() - 4);
        for (int i = 0; i < n.length() - 1; i++) {
            if (n.charAt(i) == '-' && Character.isDigit(n.charAt(i + 1))) return n.substring(0, i);
        }
        return n;
    }

    /** True when the jar's versionless name, or its full file name, is listed. */
    public static boolean ignored(Set<String> entries, Path jar) {
        return !entries.isEmpty()
                && (entries.contains(name(jar)) || entries.contains(jar.getFileName().toString()));
    }
}
