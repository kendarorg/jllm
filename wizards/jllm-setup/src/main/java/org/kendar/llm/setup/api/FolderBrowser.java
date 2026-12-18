package org.kendar.llm.setup.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.setup.SetupException;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * The browse button of path fields: lists one folder of the machine the setup runs on. A browser page cannot tell the
 * server a local path, so the page asks for the listing and the user picks from it.
 */
final class FolderBrowser {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_ENTRIES = 2000;

    private final Path start;

    FolderBrowser(Path start) {
        this.start = start;
    }

    /**
     * @param path   the folder to list; blank = the folder the setup was started in. A file lists its folder; a path
     *               that does not exist lists its nearest existing parent
     * @param files  whether files are listed too (a file field), or only folders
     * @param suffix with {@code files}, only files ending so ({@code .jar}, {@code .md}); null = every file
     */
    ObjectNode list(String path, boolean files, String suffix) {
        Path dir = resolve(path);
        ObjectNode out = MAPPER.createObjectNode();
        out.put("path", dir.toString());
        out.put("parent", dir.getParent() == null ? null : dir.getParent().toString());
        ArrayNode roots = out.putArray("roots");
        FileSystems.getDefault().getRootDirectories().forEach(root -> roots.add(root.toString()));
        ArrayNode entries = out.putArray("entries");
        String lowerSuffix = suffix == null || suffix.isBlank() ? null : suffix.toLowerCase(Locale.ROOT);
        try (Stream<Path> list = Files.list(dir)) {
            List<Path> sorted = list
                    .filter(p -> Files.isDirectory(p) || (files && Files.isRegularFile(p) && (lowerSuffix == null
                            || p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(lowerSuffix))))
                    .sorted(Comparator.comparing((Path p) -> !Files.isDirectory(p))
                            .thenComparing(p -> p.getFileName().toString().toLowerCase(Locale.ROOT)))
                    .limit(MAX_ENTRIES)
                    .toList();
            for (Path p : sorted) {
                entries.addObject()
                        .put("name", p.getFileName().toString())
                        .put("path", p.toString())
                        .put("dir", Files.isDirectory(p));
            }
        } catch (IOException | SecurityException e) {
            out.put("error", "Cannot list " + dir + ": " + e.getMessage());
        }
        return out;
    }

    private Path resolve(String path) {
        Path dir;
        try {
            dir = path == null || path.isBlank() ? start : Path.of(path.strip());
        } catch (InvalidPathException e) {
            throw SetupException.badRequest("Not a valid path: " + path);
        }
        dir = dir.toAbsolutePath().normalize();
        while (dir != null && !Files.isDirectory(dir)) {
            dir = dir.getParent();
        }
        return dir == null ? start.toAbsolutePath().normalize() : dir;
    }
}
