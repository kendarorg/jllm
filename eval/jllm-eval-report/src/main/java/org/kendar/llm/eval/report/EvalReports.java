package org.kendar.llm.eval.report;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * The reports of an eval-results folder, regenerated from the files on disk without running the suite. The folder
 * holds one folder per model with its {@code run-<date>} folders, {@code history/} (one recap per run and
 * {@code INDEX.md}) and {@code summary/} (the cross-model comparison). Nothing is written outside it.
 */
public final class EvalReports {

    /**
     * One recap of the history.
     *
     * @param name          {@code <date>_<model>}, the file name without extension
     * @param markdown      the recap Markdown, null when only the json is there
     * @param json          the recap json, null when only the Markdown is there (a fresh clone): the other fields are
     *                      then empty
     * @param startTime     ISO instant, empty when unknown
     * @param endTime       ISO instant, empty when unknown
     * @param baseline      this run was stored as the baseline of its model
     * @param baselineDelta overall pass rate minus the baseline's, null when there was no baseline to compare with
     */
    public record Recap(String name, Path markdown, Path json, String model, String target, String judge,
                        boolean selfGraded, String commit, boolean dirty, String startTime, String endTime,
                        int cases, double passRate, boolean baseline, Double baselineDelta) {
    }

    private final Path root;

    /** @param evalResultsDir the eval-results folder (jllm-eval's {@code eval.outputDir}) */
    public EvalReports(Path evalResultsDir) {
        this.root = evalResultsDir;
    }

    public Path historyDir() {
        return root.resolve("history");
    }

    public Path summaryDir() {
        return root.resolve("summary");
    }

    /** The recaps of the history, oldest first. */
    public List<Recap> list() {
        try {
            TreeMap<String, Path[]> files = new TreeMap<>();
            if (Files.isDirectory(historyDir())) {
                try (Stream<Path> s = Files.list(historyDir())) {
                    for (Path p : (Iterable<Path>) s.sorted()::iterator) {
                        String n = p.getFileName().toString();
                        if (n.equals("INDEX.md")) continue;
                        if (n.endsWith(".md")) files.computeIfAbsent(base(n, 3), k -> new Path[2])[0] = p;
                        else if (n.endsWith(".json")) files.computeIfAbsent(base(n, 5), k -> new Path[2])[1] = p;
                    }
                }
            }
            List<Recap> out = new ArrayList<>();
            for (var e : files.entrySet()) out.add(recap(e.getKey(), e.getValue()[0], e.getValue()[1]));
            return out;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String base(String fileName, int ext) {
        return fileName.substring(0, fileName.length() - ext);
    }

    private static Recap recap(String name, Path md, Path json) throws IOException {
        if (json == null) return new Recap(name, md, null, "", "", "", false, "", false, "", "", 0, 0, false, null);
        JsonNode s = ResultLoader.MAPPER.readTree(json.toFile());
        JsonNode r = s.path("run");
        JsonNode b = s.path("baseline");
        return new Recap(name, md, json, r.path("model").asText(), r.path("target").asText(),
                ReportBuilder.judge(r), r.path("selfGraded").asBoolean(), r.path("commit").asText(""),
                r.path("dirty").asBoolean(), r.path("startTime").asText(""), r.path("endTime").asText(""),
                s.path("overall").path("cases").asInt(), s.path("overall").path("passRate").asDouble(),
                b.path("updated").asBoolean(),
                b.path("present").asBoolean() ? b.path("overallDelta").asDouble() : null);
    }

    /**
     * Rewrites {@code history/INDEX.md} from the recap json files, keeping the rows of recaps whose json is not here.
     *
     * @return the index, or nothing when there is no history folder
     */
    public List<Path> rebuildIndex() {
        if (!Files.isDirectory(historyDir())) return List.of();
        try {
            return List.of(History.rebuildIndex(historyDir()));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Renders every recap Markdown of the history again from its json; a recap with only the Markdown is left as it
     * is.
     *
     * @return the Markdown files written
     */
    public List<Path> rebuildRecaps() {
        try {
            return History.rebuildRecaps(historyDir());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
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
     * Run reports, recaps, history index and cross-model summary, in this order.
     *
     * @return every file written
     */
    public List<Path> rebuildAll() {
        List<Path> written = new ArrayList<>(rebuildRunReports());
        written.addAll(rebuildRecaps());
        written.addAll(rebuildIndex());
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
