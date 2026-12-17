package org.kendar.llm.eval.report;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * The reports of an eval-results folder, regenerated from the files on disk without running the suite. The folder
 * holds one folder per model with its {@code run-<date>} folders and {@code summary/} (the cross-model comparison).
 * Nothing is written outside it. The tracked record of the runs is the store of the eval runner ({@code eval/data}).
 */
public final class EvalReports {

    private final Path root;

    /** @param evalResultsDir the eval-results folder (jllm-eval's {@code eval.outputDir}) */
    public EvalReports(Path evalResultsDir) {
        this.root = evalResultsDir;
    }

    public Path summaryDir() {
        return root.resolve("summary");
    }

    /**
     * Renders report.md and report.html of every run folder again from its summary.json. The summary is not
     * recomputed: costs, baseline comparison and end time stay as the run wrote them.
     *
     * @return the files written
     */
    public List<Path> rebuildRunReports() {
        try {
            List<Path> written = new ArrayList<>();
            for (Path run : runs()) written.addAll(ReportBuilder.rerender(run));
            return written;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The latest run folder (with a summary.json) of every model folder, by model folder name. */
    public List<Path> latestRuns() {
        try {
            List<Path> latest = new ArrayList<>();
            for (Path m : modelDirs()) {
                runsOf(m).stream().max(Comparator.comparing(r -> r.getFileName().toString())).ifPresent(latest::add);
            }
            return latest;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Rewrites {@code summary/merged.json}, {@code merged.md} and {@code merged.html} from the traces of the latest
     * run of every model, as the end of a run does (without costs).
     *
     * @return the files written, nothing when there is no run
     */
    public List<Path> rebuildSummary() {
        List<Path> latest = latestRuns();
        if (latest.isEmpty()) return List.of();
        rebuildSummary(latest, SecretMask.NONE);
        return List.of(summaryDir().resolve("merged.json"), summaryDir().resolve("merged.md"),
                summaryDir().resolve("merged.html"));
    }

    /** The cross-model summary of the given runs, masked: what the end of a run writes. */
    public JsonNode rebuildSummary(List<Path> runDirs, SecretMask mask) {
        return ReportMerger.merge(runDirs, summaryDir(), mask);
    }

    /**
     * Run reports and cross-model summary, in this order.
     *
     * @return every file written
     */
    public List<Path> rebuildAll() {
        List<Path> written = new ArrayList<>(rebuildRunReports());
        written.addAll(rebuildSummary());
        return written;
    }

    /** Every run folder with a summary.json, by model folder then run folder. */
    private List<Path> runs() throws IOException {
        List<Path> out = new ArrayList<>();
        for (Path m : modelDirs()) out.addAll(runsOf(m));
        return out;
    }

    private List<Path> modelDirs() throws IOException {
        if (!Files.isDirectory(root)) return List.of();
        try (Stream<Path> s = Files.list(root)) {
            return s.filter(Files::isDirectory).sorted().toList();
        }
    }

    private static List<Path> runsOf(Path modelDir) throws IOException {
        try (Stream<Path> s = Files.list(modelDir)) {
            return s.filter(r -> r.getFileName().toString().startsWith("run-")
                    && Files.exists(r.resolve("summary.json"))).sorted().toList();
        }
    }
}
