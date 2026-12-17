package org.kendar.llm.evalrunner.report;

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
 * {@code report} object of {@code run.json}, {@code score.json} of a mini/opencode batch):
 * <ul>
 *     <li>{@code <bench>/<run>/summary.md} of every run;</li>
 *     <li>{@code <bench>/index.md}: one row per run of a benchmark;</li>
 *     <li>the total of a batched run;</li>
 *     <li>{@code eval/index.md}: one row per run of every harness; {@code eval/results.json}: one line per finished run,
 *     appended once.</li>
 * </ul>
 */
public final class Reports {
    /** Outcome of {@link #record}. */
    public enum Recorded {
        /** appended to eval/results.json (and the indexes rebuilt) */
        RECORDED,
        /** already in eval/results.json: the indexes were rebuilt */
        ALREADY,
        /** no scored batch: nothing written */
        NOTHING
    }

    private final Path results;

    /** {@code results}: the {@code eval/results} folder; {@code eval/index.md} and {@code eval/results.json} are next to it. */
    public Reports(Path results) {
        this.results = results.toAbsolutePath().normalize();
    }

    public Path results() {
        return results;
    }

    /**
     * Writes {@code <runDir>/summary.md} from {@code <runDir>/run.json} {@code report} or, for a mini/opencode batch, from
     * {@code <runDir>/score.json}. A single run (not a batch {@code <stamp>-bNN}, not fake) is finished here: its row in
     * {@code <bench>/index.md}, {@code eval/index.md} and, when final or capped, scored (label not Patch) and not there yet, a line of
     * {@code eval/results.json}.
     *
     * @return the summary written; empty when the folder holds neither a run.json report nor a score.json
     */
    public Optional<Path> renderSummary(Path runDir) {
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
        if (!info.fake() && !BenchIndex.BATCH_ID.matcher(info.runId()).matches()) {
            Path bench = results.resolve(info.benchmark());
            BenchIndex.updateIndex(bench.resolve("index.md"), info, rows);
            MainIndex.write(results);
            String status = info.status();
            if ((status.equals("final") || status.startsWith("capped")) && !"Patch".equals(info.label())
                    && !MainIndex.recorded(results).contains(MainIndex.key(info.benchmark(), info.runId()))) {
                Totals t = Totals.of(rows);
                MainIndex.appendResult(results, info.benchmark(), new Aggregate(SummaryRenderer.head(info.date(), 10),
                        info.runId(), 0, info.model(), info.harness(), status, t.passed(), t.tasks(), t.costUsd(), t.tokens(),
                        "harness-bench".equals(info.benchmark()) ? t.thinking() : null, t.durationMs() / 1000,
                        info.commit().isEmpty() ? List.of() : List.of(SummaryRenderer.head(info.commit(), 12)),
                        info.runId() + "/summary.md"));
            }
        }
        return Optional.of(summary);
    }

    /**
     * Renders the summary of every run folder under {@code dir} (down to three levels, e.g. {@code results/mini/<stamp>/batch-NN})
     * whose {@code run.json} or {@code score.json} is newer than its summary.md, or that has none.
     *
     * @return the summaries written
     */
    public List<Path> renderSummaries(Path dir) {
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
                renderSummary(d).ifPresent(written::add);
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
    public RunTotal.Written writeTotal(String bench, String stamp) {
        renderSummaries(results.resolve(bench));
        return RunTotal.write(results, bench, stamp);
    }

    /** Every run on disk, batched and single, for a UI to list. */
    public List<RunEntry> findRuns() {
        return RunFinder.find(results);
    }

    /** Renders the stale summaries, re-upserts the collapsed row of every final batched run into its {@code <bench>/index.md}, then rebuilds {@code eval/index.md}. */
    public List<Path> rebuildIndex() {
        renderSummaries(results);
        List<Path> written = new ArrayList<>();
        for (RunEntry r : findRuns()) {
            if (r.batched() && r.isFinal() && !MainIndex.BATCH_FOLDER_BENCHES.contains(r.bench())) {
                BenchIndex.finishBatches(results.resolve(r.bench()), r.bench(), r.stamp());
                Path f = results.resolve(r.bench()).resolve("index.md");
                if (!written.contains(f)) {
                    written.add(f);
                }
            }
        }
        written.add(writeMainIndex());
        return written;
    }

    /** Rebuilds {@code eval/index.md}. */
    public Path writeMainIndex() {
        return MainIndex.write(results);
    }

    /** Renders the stale summaries of {@code bench}, then records a finished batched run once: its index rows and, the first time only, a line of {@code eval/results.json}. */
    public Recorded record(String bench, String stamp) {
        renderSummaries(results.resolve(bench));
        boolean folders = MainIndex.BATCH_FOLDER_BENCHES.contains(bench);
        if (!MainIndex.recorded(results).contains(MainIndex.key(bench, stamp))) {
            Aggregate agg = folders ? MainIndex.aggregateMini(results.resolve(bench).resolve(stamp))
                    : BenchIndex.aggregateBatches(results.resolve(bench), stamp);
            if (agg == null) {
                return Recorded.NOTHING;
            }
            if (!folders) {
                BenchIndex.finishBatches(results.resolve(bench), bench, stamp);
            }
            writeMainIndex();
            MainIndex.appendResult(results, bench, agg);
            return Recorded.RECORDED;
        }
        if (!folders && BenchIndex.aggregateBatches(results.resolve(bench), stamp) != null) {
            BenchIndex.finishBatches(results.resolve(bench), bench, stamp);
        }
        writeMainIndex();
        return Recorded.ALREADY;
    }

    /**
     * Every batch of a run is done: writes its total and, when every batch has a final result, records it
     * ({@link #record}); NOTHING when the run is not final.
     */
    public Recorded finishRun(String bench, String stamp) {
        RunTotal.Written total = writeTotal(bench, stamp);
        boolean isFinal = findRuns().stream().anyMatch(r -> r.bench().equals(bench) && r.stamp().equals(stamp) && r.batched() && r.isFinal());
        return total.complete() && isFinal ? record(bench, stamp) : Recorded.NOTHING;
    }
}
