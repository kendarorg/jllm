package org.kendar.llm.evalrunner;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.kendar.llm.evalrunner.bench.Bench;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** The jllm repository the runner works on: bench presets, run folders and the readable files under {@code eval/}. */
public final class Workspace {

    /** Files the results view can open; the runner logs are under {@link #LOG_DIR}. */
    public static final List<String> INDEXES = List.of(
            "eval/index.md",
            "eval/data/harness-bench/index.md",
            "eval/data/swe-bench/index.md",
            "eval/data/jllm-eval/index.md",
            "eval/README.md");
    public static final String LOG_DIR = "eval/results/_runner";

    private static final long MAX_READ = 4L * 1024 * 1024;
    private static final Set<String> READABLE = Set.of(".md", ".log", ".json", ".jsonl", ".txt", ".env");
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Path root;
    private final Path eval;

    public Workspace(Path root) {
        this.root = root.toAbsolutePath().normalize();
        this.eval = this.root.resolve("eval");
    }

    /**
     * The repository root: {@code --repo} when given, else the first folder holding {@code eval/README.md} and
     * {@code pom.xml}, going up from the working directory, then from the runner jar.
     */
    public static Optional<Path> find(Path start, Path jar) {
        for (Path from : new Path[]{start, jar}) {
            for (Path dir = from == null ? null : from.toAbsolutePath().normalize(); dir != null; dir = dir.getParent()) {
                if (Files.isRegularFile(dir.resolve("eval").resolve("README.md")) && Files.isRegularFile(dir.resolve("pom.xml"))) {
                    return Optional.of(dir);
                }
            }
        }
        return Optional.empty();
    }

    public Path root() {
        return root;
    }

    public Path resolve(String relative) {
        return root.resolve(relative).normalize();
    }

    public Path logDir() {
        return resolve(LOG_DIR);
    }

    /** The folder of the preset files, shared by every bench. */
    public static final String PRESET_DIR = "eval/presets";

    /** The {@code *.env} files of {@link #PRESET_DIR}, by name. */
    public List<String> presets() {
        Path dir = resolve(PRESET_DIR);
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> list = Files.list(dir)) {
            return list.filter(Files::isRegularFile)
                    .map(p -> p.getFileName().toString())
                    .filter(n -> n.endsWith(".env") && NAME.matcher(n).matches())
                    .sorted()
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public String preset(String name) {
        if (!presets().contains(name)) {
            throw RunnerException.notFound("No preset '" + name + "'");
        }
        return read(resolve(PRESET_DIR).resolve(name));
    }

    public record Run(String name, String dir, long modified, boolean summary, String model, Boolean scored,
                      Integer rows) {
    }

    /** The run folders of a bench, newest first. */
    public List<Run> runs(Bench bench) {
        if (bench.runs() == null) {
            return List.of();
        }
        List<Run> out = new ArrayList<>();
        for (String relative : bench.runs().dirs()) {
            Path dir = resolve(relative);
            if (!Files.isDirectory(dir)) {
                continue;
            }
            try (Stream<Path> list = Files.list(dir)) {
                list.filter(Files::isDirectory)
                        .filter(p -> NAME.matcher(p.getFileName().toString()).matches())
                        .filter(p -> !p.getFileName().toString().startsWith("_"))
                        .forEach(p -> out.add(run(relative, p)));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        out.sort(Comparator.comparing(Run::name).reversed());
        return out;
    }

    /** The folder of the run {@code name} of a bench; refused when it is not one of its runs. */
    public Path run(Bench bench, String name) {
        if (bench.runs() == null || name == null || !NAME.matcher(name).matches()) {
            throw RunnerException.badRequest("Invalid run name");
        }
        for (String relative : bench.runs().dirs()) {
            Path dir = resolve(relative).resolve(name);
            if (Files.isDirectory(dir)) {
                return dir;
            }
        }
        throw RunnerException.notFound("No run '" + name + "' of " + bench.title());
    }

    private Run run(String relative, Path dir) {
        String name = dir.getFileName().toString();
        long modified = 0;
        try {
            modified = Files.getLastModifiedTime(dir).toMillis();
        } catch (IOException ignored) {
            // keeps 0
        }
        String model = null;
        Boolean scored = null;
        Integer rows = null;
        Path json = dir.resolve("run.json");
        if (Files.isRegularFile(json)) {
            try {
                JsonNode run = MAPPER.readTree(json.toFile());
                JsonNode spec = run.path("spec");
                if (spec.hasNonNull("model")) {
                    model = (spec.hasNonNull("provider") ? spec.get("provider").asText() + "/" : "") + spec.get("model").asText();
                }
                if (run.has("scored")) {
                    scored = run.get("scored").asBoolean();
                }
                if (run.path("rows").isArray()) {
                    rows = run.get("rows").size();
                }
            } catch (IOException ignored) {
                // a run.json being written or broken: listed without details
            }
        }
        return new Run(name, relative + "/" + name, modified, Files.isRegularFile(dir.resolve("summary.md")), model, scored, rows);
    }

    public record Entry(String name, String path, boolean directory, long size, long modified) {
    }

    /** The entries of a folder under {@code eval/}: sub-folders and readable files. */
    public List<Entry> list(String relative) {
        Path dir = inside(relative);
        if (!Files.isDirectory(dir)) {
            throw RunnerException.notFound("No folder " + relative);
        }
        try (Stream<Path> list = Files.list(dir)) {
            return list.filter(p -> Files.isDirectory(p) || readable(p))
                    .filter(p -> !p.getFileName().toString().startsWith("."))
                    .map(p -> {
                        try {
                            boolean folder = Files.isDirectory(p);
                            return new Entry(p.getFileName().toString(), relative(p), folder,
                                    folder ? 0 : Files.size(p), Files.getLastModifiedTime(p).toMillis());
                        } catch (IOException e) {
                            throw new UncheckedIOException(e);
                        }
                    })
                    .sorted(Comparator.comparing(Entry::directory).reversed().thenComparing(Entry::name, Comparator.reverseOrder()))
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** A text file under {@code eval/} (Markdown, logs, JSON). */
    public String readFile(String relative) {
        Path file = inside(relative);
        if (!Files.isRegularFile(file) || !readable(file)) {
            throw RunnerException.notFound("No readable file " + relative);
        }
        return read(file);
    }

    public boolean exists(String relative) {
        return Files.exists(resolve(relative));
    }

    public String relative(Path path) {
        return root.relativize(path.toAbsolutePath().normalize()).toString().replace('\\', '/');
    }

    /** A path under {@code eval/}, also after resolving links; anything else is refused. */
    private Path inside(String relative) {
        if (relative == null || relative.isBlank() || relative.contains("\0")) {
            throw RunnerException.badRequest("A path is required");
        }
        Path path = root.resolve(relative.replace('\\', '/')).normalize();
        if (!path.startsWith(eval)) {
            throw RunnerException.badRequest("Only files under eval/ can be read");
        }
        try {
            if (Files.exists(path) && !path.toRealPath().startsWith(eval.toRealPath())) {
                throw RunnerException.badRequest("Only files under eval/ can be read");
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return path;
    }

    private static boolean readable(Path file) {
        String name = file.getFileName().toString();
        int dot = name.lastIndexOf('.');
        return dot > 0 && READABLE.contains(name.substring(dot).toLowerCase());
    }

    private static String read(Path file) {
        try {
            if (Files.size(file) > MAX_READ) {
                throw RunnerException.badRequest("File too large to show: " + file.getFileName());
            }
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (java.nio.charset.MalformedInputException e) {
            try {
                return new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1);
            } catch (IOException io) {
                throw new UncheckedIOException(io);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
