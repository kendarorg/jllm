package org.kendar.llm.setup.draft;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

public final class DraftStore {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<LinkedHashMap<String, JsonNode>> SECTIONS = new TypeReference<>() {
    };
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS").withZone(ZoneOffset.UTC);

    private final Path root;

    public DraftStore(Path root) {
        this.root = root;
    }

    /**
     * Creates the draft folder when missing, readable by its owner only where the file system has POSIX permissions:
     * it holds password hashes and, in {@code backups/}, exports of the target. A folder that exists is left as it is.
     */
    public void createRoot() {
        if (Files.isDirectory(root)) {
            return;
        }
        try {
            Files.createDirectories(root.toAbsolutePath().getParent());
            if (root.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                Files.createDirectory(root, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            } else {
                Files.createDirectory(root);
            }
        } catch (java.nio.file.FileAlreadyExistsException e) {
            // created meanwhile
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot create the draft folder " + root, e);
        }
    }

    public Path root() {
        return root;
    }

    public Optional<DraftMeta> meta() {
        Path file = metaFile();
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        return Optional.of(read(file, DraftMeta.class));
    }

    public Map<String, JsonNode> sections() {
        Path file = settingsFile();
        if (!Files.isRegularFile(file)) {
            return new LinkedHashMap<>();
        }
        return read(file, SECTIONS);
    }

    public void write(DraftMeta meta, Map<String, JsonNode> sections) {
        writeAtomically(settingsFile(), sections);
        writeMeta(meta);
    }

    /** The file-store folders of roles and users, in the layout jllm reads ({@code webauth/permissions}, {@code webauth/users}). */
    public Path permissionsDir() {
        return root.resolve("webauth").resolve("permissions");
    }

    public Path usersDir() {
        return root.resolve("webauth").resolve("users");
    }

    public void writeMeta(DraftMeta meta) {
        writeAtomically(metaFile(), meta);
    }

    /** A new empty folder inside the draft folder, to build roles and users in before they replace the draft's. */
    public Path newStage() {
        createRoot();
        try {
            return Files.createTempDirectory(root, ".start-stage-");
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot create a staging folder in " + root, e);
        }
    }

    /** Replaces the draft's roles and users by the {@code permissions} and {@code users} folders of {@code stage}. */
    public void replacePeople(Path stage) {
        deleteTree(permissionsDir());
        deleteTree(usersDir());
        try {
            Files.createDirectories(permissionsDir().getParent());
            for (Path[] move : new Path[][]{{stage.resolve("permissions"), permissionsDir()}, {stage.resolve("users"), usersDir()}}) {
                if (Files.isDirectory(move[0])) {
                    Files.move(move[0], move[1]);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot move the imported roles and users into " + root, e);
        }
    }

    public static void deleteQuietly(Path dir) {
        try {
            deleteTree(dir);
        } catch (UncheckedIOException e) {
            // a leftover staging folder is harmless
        }
    }

    public Optional<Path> backup(Instant now) {
        Path[] files = {settingsFile(), metaFile()};
        if (Arrays.stream(files).noneMatch(Files::isRegularFile) && !Files.isDirectory(permissionsDir())
                && !Files.isDirectory(usersDir())) {
            return Optional.empty();
        }
        Path dir = root.resolve("backups").resolve(STAMP.format(now));
        try {
            Files.createDirectories(dir);
            for (Path file : files) {
                if (Files.isRegularFile(file)) {
                    Files.copy(file, dir.resolve(file.getFileName()), StandardCopyOption.REPLACE_EXISTING);
                }
            }
            copyTree(permissionsDir(), dir.resolve("permissions"));
            copyTree(usersDir(), dir.resolve("users"));
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot back up the draft to " + dir, e);
        }
        return Optional.of(dir);
    }

    private Path settingsFile() {
        return root.resolve("webauth").resolve("stored-settings.json");
    }

    private Path metaFile() {
        return root.resolve("draft.json");
    }

    private static <T> T read(Path file, Class<T> type) {
        try {
            return MAPPER.readValue(file.toFile(), type);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + file, e);
        }
    }

    private static <T> T read(Path file, TypeReference<T> type) {
        try {
            return MAPPER.readValue(file.toFile(), type);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + file, e);
        }
    }

    private static void copyTree(Path from, Path to) throws IOException {
        if (!Files.isDirectory(from)) {
            return;
        }
        try (Stream<Path> files = Files.walk(from)) {
            for (Path file : files.toList()) {
                Path target = to.resolve(from.relativize(file).toString());
                if (Files.isDirectory(file)) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(file, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    private static void deleteTree(Path dir) {
        if (!Files.isDirectory(dir)) {
            return;
        }
        try (Stream<Path> files = Files.walk(dir)) {
            for (Path file : files.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(file);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot remove " + dir, e);
        }
    }

    private void writeAtomically(Path target, Object value) {
        createRoot();
        try {
            Files.createDirectories(target.getParent());
            Path tmp = Files.createTempFile(target.getParent(), target.getFileName().toString(), ".tmp");
            try {
                MAPPER.writeValue(tmp.toFile(), value);
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot write " + target, e);
        }
    }
}
