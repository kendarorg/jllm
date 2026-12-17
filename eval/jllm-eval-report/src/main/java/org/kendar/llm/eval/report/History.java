package org.kendar.llm.eval.report;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * The permanent, compact history of the evals: one recap per run, named {@code <date>_<model>} ({@code .md} for
 * reading, {@code .json} for tools), and an {@code INDEX.md} listing every run, oldest first. Traces stay in the run
 * folders and can be deleted; the history is small enough to commit.
 */
public final class History {

    private History() {
    }

    /**
     * Copies the report and the summary of a finished run (after {@link ReportBuilder#build}) into {@code historyDir},
     * adds target and commit from run.json, and rewrites the index.
     *
     * @return the recap markdown file
     */
    public static Path record(Path runDir, Path historyDir) {
        try {
            ObjectNode summary = (ObjectNode) ResultLoader.MAPPER.readTree(runDir.resolve("summary.json").toFile());
            JsonNode meta = ResultLoader.MAPPER.readTree(runDir.resolve("run.json").toFile());
            ObjectNode run = (ObjectNode) summary.path("run");
            run.put("target", meta.path("targetType").asText("") + ":" + meta.path("targetName").asText(""));
            run.put("quantization", meta.path("quantization").asText(""));
            run.put("contextTokens", meta.path("contextTokens").asInt());
            JsonNode build = meta.path("build");
            run.put("commit", build.path("commit").asText("unknown"));
            run.put("dirty", build.path("dirty").asBoolean());
            run.put("endTime", Instant.now().toString());
            String name = stamp(run.path("runFolder").asText(runDir.getFileName().toString())) + "_"
                    + ReportBuilder.safe(run.path("model").asText("model"));
            Files.createDirectories(historyDir);
            Files.writeString(historyDir.resolve(name + ".json"),
                    ResultLoader.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(summary),
                    StandardCharsets.UTF_8);
            Path md = historyDir.resolve(name + ".md");
            Files.writeString(md, Files.readString(runDir.resolve("report.md"), StandardCharsets.UTF_8),
                    StandardCharsets.UTF_8);
            rebuildIndex(historyDir);
            return md;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** {@code run-20261117-143000} to {@code 20261117-143000}. */
    static String stamp(String runFolder) {
        return runFolder.startsWith("run-") ? runFolder.substring(4) : runFolder;
    }

    /** Row of the index, from its link {@code [<recap>.md](<recap>.md)}. */
    private static final java.util.regex.Pattern ROW = java.util.regex.Pattern.compile(
            "^\\|.*\\[([^\\]]+)\\.md]\\(\\1\\.md\\) \\|\\s*$");

    /**
     * Rewrites INDEX.md, oldest first: one row per recap json file, plus the rows of the previous index whose json is
     * not here (only the Markdown is committed, so a fresh clone has the rows but not the json files).
     */
    public static Path rebuildIndex(Path historyDir) throws IOException {
        List<Path> files = recapJsons(historyDir);
        java.util.TreeMap<String, String> rows = new java.util.TreeMap<>();
        Path index = historyDir.resolve("INDEX.md");
        if (Files.exists(index)) {
            for (String line : Files.readAllLines(index, StandardCharsets.UTF_8)) {
                java.util.regex.Matcher m = ROW.matcher(line);
                if (m.matches()) rows.put(m.group(1), line.strip() + "\n");
            }
        }
        for (Path f : files) {
            StringBuilder sb = new StringBuilder();
            JsonNode s = ResultLoader.MAPPER.readTree(f.toFile());
            JsonNode r = s.path("run");
            JsonNode o = s.path("overall");
            JsonNode b = s.path("baseline");
            String judge = r.path("judgeModel").asText() + (r.path("selfGraded").asBoolean() ? " (self-graded)" : "");
            boolean stored = b.path("updated").asBoolean();
            String delta = b.path("present").asBoolean()
                    ? String.format("%+.1f pts", b.path("overallDelta").asDouble() * 100) + (stored ? " (new baseline)" : "")
                    : stored ? "baseline" : "no baseline";
            String base = f.getFileName().toString();
            base = base.substring(0, base.length() - 5);
            int k = r.path("reportK").asInt(1);
            String commit = r.path("commit").asText("unknown");
            if (commit.length() > 8) commit = commit.substring(0, 8);
            sb.append("| ").append(localTime(r.path("startTime").asText(""))).append(" | ")
                    .append(localTime(r.path("endTime").asText(""))).append(" | ").append(r.path("model").asText())
                    .append(" | ").append(r.path("target").asText()).append(" | ").append(judge)
                    .append(" | ").append(commit).append(r.path("dirty").asBoolean() ? " (dirty)" : "")
                    .append(" | ").append(o.path("cases").asInt())
                    .append(" | ").append(String.format("%.1f%%", o.path("passRate").asDouble() * 100))
                    .append(" | ").append(kText(o, "passAtK", k)).append(" | ").append(kText(o, "passPowK", k))
                    .append(" | ").append(Math.round(o.path("tokens").path("perTrial").asDouble()))
                    .append(" | ").append(delta).append(" | [").append(base).append(".md](").append(base)
                    .append(".md) |\n");
            rows.put(base, sb.toString());
        }
        StringBuilder sb = new StringBuilder("# Eval history\n\n");
        sb.append("| start | end | model | target | judge | commit | cases | pass rate | pass@k | pass^k | tokens/trial | vs baseline | recap |\n");
        sb.append("|---|---|---|---|---|---|---|---|---|---|---|---|---|\n");
        rows.values().forEach(sb::append);
        Files.writeString(index, sb.toString(), StandardCharsets.UTF_8);
        return index;
    }

    /**
     * Renders every recap Markdown again from its json (the summary the run wrote, with target and commit added).
     *
     * @return the Markdown files written, oldest first
     */
    static List<Path> rebuildRecaps(Path historyDir) throws IOException {
        List<Path> written = new ArrayList<>();
        for (Path f : recapJsons(historyDir)) {
            String base = f.getFileName().toString();
            Path md = historyDir.resolve(base.substring(0, base.length() - 5) + ".md");
            Files.writeString(md, ReportBuilder.markdown(ResultLoader.MAPPER.readTree(f.toFile())),
                    StandardCharsets.UTF_8);
            written.add(md);
        }
        return written;
    }

    /** The recap json files of the history folder, oldest first; none when the folder does not exist. */
    static List<Path> recapJsons(Path historyDir) throws IOException {
        List<Path> files = new ArrayList<>();
        if (!Files.isDirectory(historyDir)) return files;
        try (Stream<Path> s = Files.list(historyDir)) {
            s.filter(p -> p.getFileName().toString().endsWith(".json")).sorted().forEach(files::add);
        }
        return files;
    }

    /** pass@k or pass^k of the overall scope at the run's largest k, with the k; {@code n/a} when not measured. */
    private static String kText(JsonNode overall, String metric, int k) {
        JsonNode v = overall.path(metric).path(String.valueOf(k));
        if (v.isMissingNode()) return "n/a (k=" + k + ")";
        return String.format("%.1f%% (k=%d)", v.asDouble() * 100, k);
    }

    private static final DateTimeFormatter LOCAL = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** ISO instant to local {@code yyyy-MM-dd HH:mm:ss}; {@code -} when missing or unparsable. */
    static String localTime(String iso) {
        if (iso.isBlank()) return "-";
        try {
            return LOCAL.format(Instant.parse(iso).atZone(ZoneId.systemDefault()));
        } catch (DateTimeParseException e) {
            return "-";
        }
    }
}
