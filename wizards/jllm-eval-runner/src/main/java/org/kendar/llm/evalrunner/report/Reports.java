package org.kendar.llm.evalrunner.report;

import org.kendar.llm.evalrunner.store.StoreImport;
import org.kendar.llm.evalrunner.store.StoreService;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * The reports of the benchmark results under {@code eval/results} (the producers write only raw data: the
 * {@code report} object of {@code run.json}, {@code score.json} of a mini/opencode batch), all git-ignored:
 * {@code <bench>/<run>/summary.md} of every run and the total of a batched run. A finished run is recorded in the
 * tracked store {@code eval/data} ({@link StoreService}), which rewrites {@code eval/index.md} and the pages under
 * {@code eval/data/}.
 */
public final class Reports {
    /** Outcome of {@link #record}. */
    public enum Recorded {
        /** added to the store */
        RECORDED,
        /** already in the store: replaced from the raw output */
        ALREADY,
        /** no scored batch: nothing written */
        NOTHING
    }

    private final Path results;
    private final StoreService store;

    /** {@code results}: the {@code eval/results} folder of the repository. */
    public Reports(Path results) {
        this.results = results.toAbsolutePath().normalize();
        this.store = new StoreService(this.results.getParent().getParent());
    }

    public Path results() {
        return results;
    }

    public StoreService store() {
        return store;
    }

    /**
     * Writes {@code <runDir>/summary.md} from {@code <runDir>/run.json} {@code report} or, for a mini/opencode batch, from
     * {@code <runDir>/score.json}. A single run (not a batch {@code <stamp>-bNN}, not fake) that is final or capped and
     * scored (label not Patch) is recorded in the store.
     *
     * @param job the job that produced the run, null when not known
     * @return the summary written; empty when the folder holds neither a run.json report nor a score.json
     */
    public Optional<Path> renderSummary(Path runDir, String job) {
        if (Files.isRegularFile(runDir.resolve("score.json"))) {
            return Optional.of(MiniScore.writeSummary(runDir));
        }
        Optional<RunReport> report = RunReport.read(runDir);
        if (report.isEmpty()) {
            return Optional.empty();
        }
        RunInfo info = report.get().info();
        List<TaskRow> rows = report.get().rows();
        Path summary = runDir.resolve("summary.md");
        PyFmt.writeText(summary, SummaryRenderer.render(info, rows));
        String status = info.status();
        if (!info.fake() && !BenchIndex.BATCH_ID.matcher(info.runId()).matches()
                && (status.equals("final") || status.startsWith("capped")) && !"Patch".equals(info.label())) {
            String bench = runDir.getParent().getFileName().toString();
            StoreImport.fromResults(store.repo(), bench, info.runId(), jobs(job)).ifPresent(store::record);
        }
        return Optional.of(summary);
    }

    /**
     * Renders the summary of every run folder under {@code dir} (down to three levels, e.g. {@code results/mini/<stamp>/batch-NN})
     * whose {@code run.json} or {@code score.json} is newer than its summary.md, or that has none.
     *
     * @param job the job that produced the runs, null when not known
     * @return the summaries written
     */
    public List<Path> renderSummaries(Path dir, String job) {
        List<Path> written = new ArrayList<>();
        if (!Files.isDirectory(dir)) {
            return written;
        }
        List<Path> folders;
        try (Stream<Path> s = Files.walk(dir, 3)) {
            folders = s.filter(Files::isDirectory).filter(p -> !skipped(dir, p))
                    .sorted(Comparator.comparing(Path::toString, PyFmt.CODE_POINT_ORDER)).toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        for (Path d : folders) {
            if (stale(d)) {
                renderSummary(d, job).ifPresent(written::add);
            }
        }
        return written;
    }

    private static boolean skipped(Path root, Path p) {
        for (Path part : root.relativize(p)) {
            String n = part.toString();
            if (n.startsWith("_") || n.startsWith("trial-") || n.equals("tasks")) {
                return true;
            }
        }
        return false;
    }

    private static boolean stale(Path d) {
        Path source = Files.isRegularFile(d.resolve("score.json")) ? d.resolve("score.json") : d.resolve("run.json");
        if (!Files.isRegularFile(source)) {
            return false;
        }
        Path summary = d.resolve("summary.md");
        try {
            if (!Files.isRegularFile(summary)) {
                return true;
            }
            FileTime s = Files.getLastModifiedTime(source);
            return s.compareTo(Files.getLastModifiedTime(summary)) > 0;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Writes the total of the batched run {@code stamp} of {@code bench} (stale summaries of the benchmark rendered first): {@code <bench>/<stamp>-total.md} (jllm-swe:
     * Resolved per batch, errors and warnings; harness-bench: the aggregate) or {@code <bench>/<stamp>/total.md}
     * (mini, opencode).
     */
    public RunTotal.Written writeTotal(String bench, String stamp, String job) {
        renderSummaries(results.resolve(bench), job);
        return RunTotal.write(results, bench, stamp);
    }

    /** Every run on disk, batched and single, for a UI to list. */
    public List<RunEntry> findRuns() {
        return RunFinder.find(results, store);
    }

    private static final java.util.regex.Pattern BENCH_NAME = java.util.regex.Pattern.compile("[A-Za-z0-9][A-Za-z0-9-]*");
    private static final java.util.regex.Pattern STAMP = java.util.regex.Pattern.compile("\\d{8}-\\d{6}");

    /**
     * What deleting an unfinished run removes, relative to the repository: its batch folders ({@code <stamp>-bNN}), its
     * run or plan folder ({@code <stamp>}) and its total ({@code <stamp>-*.md}) under {@code eval/results/<bench>}.
     *
     * @throws IllegalArgumentException for a bad name or a run with nothing on disk
     * @throws IllegalStateException    for a final or recorded run: those are kept
     */
    public List<String> unfinishedFiles(String bench, String stamp) {
        Path root = results.getParent().getParent();
        return unfinishedPaths(bench, stamp).stream().map(p -> root.relativize(p).toString().replace('\\', '/')).toList();
    }

    /** Deletes what {@link #unfinishedFiles} lists. */
    public List<String> deleteUnfinished(String bench, String stamp) {
        List<String> files = unfinishedFiles(bench, stamp);
        unfinishedPaths(bench, stamp).forEach(StoreService::deleteTree);
        return files;
    }

    private List<Path> unfinishedPaths(String bench, String stamp) {
        if (bench == null || stamp == null || !BENCH_NAME.matcher(bench).matches() || !STAMP.matcher(stamp).matches()) {
            throw new IllegalArgumentException("Bad run: " + bench + "/" + stamp);
        }
        Optional<RunEntry> entry = findRuns().stream().filter(r -> r.bench().equals(bench) && r.stamp().equals(stamp)).findFirst();
        if (entry.isPresent() && (entry.get().isFinal() || entry.get().recorded())) {
            throw new IllegalStateException("Run " + bench + "/" + stamp + " is " + (entry.get().recorded() ? "recorded" : "final")
                    + ": only an unfinished run is deleted here");
        }
        Path dir = results.resolve(bench);
        List<Path> out = new ArrayList<>();
        if (Files.isDirectory(dir)) {
            try (Stream<Path> s = Files.list(dir)) {
                s.filter(p -> {
                    String n = p.getFileName().toString();
                    java.util.regex.Matcher m = BenchIndex.BATCH_ID.matcher(n);
                    return n.equals(stamp) || Files.isDirectory(p) && m.matches() && m.group(1).equals(stamp)
                            || Files.isRegularFile(p) && n.startsWith(stamp + "-") && n.endsWith(".md");
                }).sorted(Comparator.comparing(p -> p.getFileName().toString())).forEach(out::add);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        if (out.isEmpty()) {
            throw new IllegalArgumentException("No run " + bench + "/" + stamp + " in eval/results");
        }
        return out;
    }

    /** Renders the stale summaries of {@code bench}, then records the run in the store (replacing it when it is there). */
    public Recorded record(String bench, String stamp, String job) {
        renderSummaries(results.resolve(bench), job);
        Optional<StoreImport.Imported> run = StoreImport.fromResults(store.repo(), bench, stamp, jobs(job));
        if (run.isEmpty()) {
            return Recorded.NOTHING;
        }
        return store.record(run.get()) ? Recorded.RECORDED : Recorded.ALREADY;
    }

    /**
     * Every batch of a run is done: writes its total and, when every batch has a final result, records it
     * ({@link #record}); NOTHING when the run is not final.
     */
    public Recorded finishRun(String bench, String stamp, String job) {
        RunTotal.Written total = writeTotal(bench, stamp, job);
        boolean isFinal = findRuns().stream().anyMatch(r -> r.bench().equals(bench) && r.stamp().equals(stamp) && r.batched() && r.isFinal());
        return total.complete() && isFinal ? record(bench, stamp, job) : Recorded.NOTHING;
    }

    private static List<String> jobs(String job) {
        return job == null ? List.of() : List.of(job);
    }
}
