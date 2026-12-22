package org.kendar.llm.evalrunner.store;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The tracked results of one eval, in {@code eval/data/}:
 * <ul>
 *     <li>{@code <eval>.jsonl}: a meta line ({@code next_note}), then one line per run ({@link StoredRun}), by id;</li>
 *     <li>{@code <yyyy><A|B>.<eval>.detail.jsonl}: one line per task result ({@link StoredTask}) of the runs started in
 *     that half-year (A: January to June, B: July to December), grouped by run, runs by id.</li>
 * </ul>
 * A run is added or replaced whole; every change rewrites the files it touches (temporary file, then rename). The
 * Markdown pages are generated from these files by {@link StorePages}.
 */
public final class EvalStore {
    /** The evals, in the order of the pages. */
    public static final List<String> EVALS = List.of("harness-bench", "swe-bench", "jllm-eval");
    private static final Pattern RUN_ID = Pattern.compile("[0-9A-Za-z][0-9A-Za-z._-]*");
    private static final Pattern STAMP = Pattern.compile("^(\\d{4})(\\d{2})\\d{2}");
    private static final Pattern ISO = Pattern.compile("^(\\d{4})-(\\d{2})");

    /** The meta line and the runs, by id. */
    public record Snapshot(int nextNote, List<StoredRun> runs) {
        public Optional<StoredRun> run(String id) {
            return runs.stream().filter(r -> r.id().equals(id)).findFirst();
        }
    }

    private final Path dir;
    private final String eval;

    public EvalStore(Path dataDir, String eval) {
        if (!EVALS.contains(eval)) {
            throw new IllegalArgumentException("unknown eval '" + eval + "'");
        }
        this.dir = dataDir.toAbsolutePath().normalize();
        this.eval = eval;
    }

    public String eval() {
        return eval;
    }

    public Path dataDir() {
        return dir;
    }

    public Path runsFile() {
        return dir.resolve(eval + ".jsonl");
    }

    /** A valid run id: letters, digits, dot, dash, underscore. */
    public static boolean validId(String id) {
        return id != null && RUN_ID.matcher(id).matches();
    }

    /** {@code 2026A} (January to June) or {@code 2026B}, from the stamp at the start of the id, else from the date. */
    public static String half(String id, String date) {
        Matcher m = STAMP.matcher(id == null ? "" : id);
        if (!m.lookingAt()) {
            m = ISO.matcher(date == null ? "" : date);
            if (!m.lookingAt()) {
                throw new IllegalArgumentException("run " + id + ": no start date in its id or date");
            }
        }
        int month = Integer.parseInt(m.group(2));
        return m.group(1) + (month <= 6 ? "A" : "B");
    }

    public Path detailFile(String half) {
        return dir.resolve(half + "." + eval + ".detail.jsonl");
    }

    /** The detail files of this eval on disk, oldest half first. */
    public List<Path> detailFiles() {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        Pattern name = Pattern.compile("^\\d{4}[AB]\\." + Pattern.quote(eval) + "\\.detail\\.jsonl$");
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> name.matcher(p.getFileName().toString()).matches())
                    .sorted(Comparator.comparing(p -> p.getFileName().toString())).toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public Snapshot read() {
        Path f = runsFile();
        if (!Files.isRegularFile(f)) {
            return new Snapshot(1, List.of());
        }
        // after a union merge of two branches there can be two meta lines, or two lines of one run: the highest note
        // number and the last line win
        int next = 1;
        Map<String, StoredRun> runs = new LinkedHashMap<>();
        for (JsonNode o : lines(f)) {
            switch (o.path("type").asText("")) {
                case "meta" -> next = Math.max(next, o.path("next_note").asInt(1));
                case "run" -> {
                    StoredRun r = StoreJson.run(o);
                    runs.put(r.id(), r);
                }
                default -> {
                    // a line type of a later version: kept out
                }
            }
        }
        for (StoredRun r : runs.values()) {
            if (r.note() != null) {
                next = Math.max(next, r.note().n() + 1);
            }
        }
        List<StoredRun> sorted = new ArrayList<>(runs.values());
        sorted.sort(Comparator.comparing(StoredRun::id));
        return new Snapshot(next, sorted);
    }

    public Optional<StoredRun> run(String id) {
        return read().run(id);
    }

    /** The task lines of one run, in file order. */
    public List<StoredTask> tasks(StoredRun run) {
        List<StoredTask> out = new ArrayList<>();
        Path f = detailFile(half(run.id(), run.date()));
        if (Files.isRegularFile(f)) {
            for (JsonNode o : lines(f)) {
                if (run.id().equals(o.path("run").asText())) {
                    out.add(StoreJson.task(o));
                }
            }
        }
        return out;
    }

    /** The task lines of every run, by run id. */
    public Map<String, List<StoredTask>> allTasks() {
        Map<String, List<StoredTask>> out = new LinkedHashMap<>();
        for (Path f : detailFiles()) {
            for (JsonNode o : lines(f)) {
                StoredTask t = StoreJson.task(o);
                out.computeIfAbsent(t.run(), k -> new ArrayList<>()).add(t);
            }
        }
        return out;
    }

    /**
     * Adds a run with its task lines, or replaces the one with the same id (its detail flag and note stay, raw paths
     * and jobs are merged).
     *
     * @return true when the run was not there before
     */
    public boolean put(StoredRun run, List<StoredTask> tasks) {
        if (!validId(run.id())) {
            throw new IllegalArgumentException("invalid run id '" + run.id() + "'");
        }
        for (StoredTask t : tasks) {
            if (!run.id().equals(t.run())) {
                throw new IllegalArgumentException("task line of run " + t.run() + " given with run " + run.id());
            }
        }
        Snapshot s = read();
        Optional<StoredRun> old = s.run(run.id());
        StoredRun stored = old.map(run::keeping).orElse(run);
        List<StoredRun> runs = new ArrayList<>(s.runs().stream().filter(r -> !r.id().equals(run.id())).toList());
        runs.add(stored);
        removeTasks(run.id());
        String half = half(run.id(), run.date());
        List<String> lines = new ArrayList<>(rawLines(detailFile(half)));
        for (StoredTask t : tasks) {
            lines.add(StoreJson.task(t).toString());
        }
        writeDetail(detailFile(half), lines);
        writeRuns(s.nextNote(), runs);
        return old.isEmpty();
    }

    /** Removes a run and its task lines; the run removed, empty when there was none. */
    public Optional<StoredRun> delete(String id) {
        Snapshot s = read();
        Optional<StoredRun> old = s.run(id);
        if (old.isEmpty()) {
            return old;
        }
        removeTasks(id);
        writeRuns(s.nextNote(), s.runs().stream().filter(r -> !r.id().equals(id)).toList());
        return old;
    }

    public StoredRun setDetail(String id, boolean on) {
        Snapshot s = read();
        StoredRun r = s.run(id).orElseThrow(() -> new IllegalArgumentException("no run " + id + " in " + eval));
        StoredRun changed = r.withDetail(on);
        writeRuns(s.nextNote(), replace(s.runs(), changed));
        return changed;
    }

    /**
     * Sets the note of a run: blank text removes it. A new note takes the next number; numbers are never given out
     * again.
     */
    public StoredRun setNote(String id, String text) {
        Snapshot s = read();
        StoredRun r = s.run(id).orElseThrow(() -> new IllegalArgumentException("no run " + id + " in " + eval));
        int next = s.nextNote();
        StoredRun.Note note;
        if (text == null || text.isBlank()) {
            note = null;
        } else if (r.note() != null) {
            note = new StoredRun.Note(r.note().n(), text);
        } else {
            note = new StoredRun.Note(next, text);
            next++;
        }
        StoredRun changed = r.withNote(note);
        writeRuns(next, replace(s.runs(), changed));
        return changed;
    }

    private static List<StoredRun> replace(List<StoredRun> runs, StoredRun changed) {
        return runs.stream().map(r -> r.id().equals(changed.id()) ? changed : r).toList();
    }

    private void removeTasks(String id) {
        for (Path f : detailFiles()) {
            List<String> kept = new ArrayList<>();
            boolean changed = false;
            for (String line : rawLines(f)) {
                if (id.equals(parse(line, f).path("run").asText())) {
                    changed = true;
                } else {
                    kept.add(line);
                }
            }
            if (changed) {
                writeDetail(f, kept);
            }
        }
    }

    private void writeRuns(int nextNote, List<StoredRun> runs) {
        List<String> lines = new ArrayList<>();
        lines.add(StoreJson.meta(eval, nextNote).toString());
        runs.stream().sorted(Comparator.comparing(StoredRun::id)).forEach(r -> lines.add(StoreJson.run(r).toString()));
        write(runsFile(), lines);
    }

    /** Writes the lines grouped by run, runs by id (stable within a run); an empty file is removed. */
    private void writeDetail(Path f, List<String> lines) {
        if (lines.isEmpty()) {
            try {
                Files.deleteIfExists(f);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return;
        }
        List<String> sorted = new ArrayList<>(lines);
        sorted.sort(Comparator.comparing(l -> parse(l, f).path("run").asText()));
        write(f, sorted);
    }

    private static void write(Path f, List<String> lines) {
        try {
            Files.createDirectories(f.getParent());
            Path tmp = f.resolveSibling("." + f.getFileName() + ".tmp");
            Files.writeString(tmp, String.join("\n", lines) + "\n", StandardCharsets.UTF_8);
            try {
                Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static List<String> rawLines(Path f) {
        if (!Files.isRegularFile(f)) {
            return List.of();
        }
        try {
            return Files.readAllLines(f, StandardCharsets.UTF_8).stream().filter(l -> !l.isBlank()).toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static List<JsonNode> lines(Path f) {
        return rawLines(f).stream().map(l -> parse(l, f)).toList();
    }

    private static JsonNode parse(String line, Path f) {
        try {
            return StoreJson.JSON.readTree(line);
        } catch (IOException e) {
            throw new UncheckedIOException("unreadable line in " + f + ": " + e.getMessage(), e);
        }
    }
}
