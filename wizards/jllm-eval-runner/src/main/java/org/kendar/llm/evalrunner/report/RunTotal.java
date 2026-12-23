package org.kendar.llm.evalrunner.report;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The total file of a batched run: {@code swe/<stamp>-total.md} and {@code {mini,opencode}/<stamp>/total.md} (Resolved per
 * batch plus the errors and warnings found in the batches), {@code harness-bench/<stamp>-total.md} (the aggregate).
 */
public final class RunTotal {
    private static final Pattern LOG_LINE = Pattern.compile("^\\s*(WARN|WARNING|ERROR|SEVERE)\\b[: ]*(.*)$",
            Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern SUMMARY_FLAGS = Pattern.compile("^- (Not scored \\(errors\\)|Over a cap \\(scored as failed\\)): (\\d+)");
    private static final Pattern RESOLVED = Pattern.compile("Resolved: (\\d+)/(\\d+)");

    /**
     * What was written.
     *
     * @param file     the total file, null when nothing was written
     * @param complete every batch has a result
     */
    public record Written(Path file, boolean complete) {
    }

    /** Per-task problems and counted log lines ({@code "WARN text" -> count}, first seen first) of one batch folder. */
    public record Findings(List<String> problems, Map<String, Integer> logs) {
    }

    private RunTotal() {
    }

    /** The total of {@code <results>/<bench>} run {@code stamp}; {@code bench} picks the layout and the format. */
    public static Written write(Path results, String bench, String stamp) {
        Path dir = results.resolve(bench);
        if ("harness-bench".equals(bench)) {
            return writeAggregate(dir, bench, stamp);
        }
        if (RunFinder.BATCH_FOLDER_BENCHES.contains(bench)) {
            Path run = dir.resolve(stamp);
            List<Path> batches = BenchIndex.dirs(run).stream().filter(p -> p.getFileName().toString().startsWith("batch-")).toList();
            return writeResolved(run.resolve("total.md"), batches);
        }
        List<Path> batches = BenchIndex.dirs(dir).stream().filter(p -> {
            Matcher m = BenchIndex.BATCH_ID.matcher(p.getFileName().toString());
            return m.matches() && m.group(1).equals(stamp);
        }).toList();
        return writeResolved(dir.resolve(stamp + "-total.md"), batches);
    }

    /** The total of the given batch folders, as batch_total.py wrote it. */
    public static Written writeResolved(Path out, List<Path> batches) {
        long ok = 0;
        long n = 0;
        List<String> missing = new ArrayList<>();
        List<String> rows = new ArrayList<>();
        List<String> problems = new ArrayList<>();
        Map<String, Integer> logs = new LinkedHashMap<>();
        for (Path d : batches) {
            String name = d.getFileName().toString();
            Path f = d.resolve("summary.md");
            Matcher m = Files.exists(f) ? RESOLVED.matcher(PyFmt.readText(f)) : null;
            Findings fi = findings(d);
            problems.addAll(fi.problems());
            fi.logs().forEach((k, v) -> logs.merge(k, v, Integer::sum));
            if (m != null && m.find()) {
                ok += Long.parseLong(m.group(1));
                n += Long.parseLong(m.group(2));
                rows.add("| " + name + " | " + m.group(1) + "/" + m.group(2) + " |");
            } else {
                missing.add(name);
            }
        }
        String total = "TOTAL resolved: " + ok + "/" + n + (n != 0 ? " (" + PyFmt.fixed(100.0 * ok / n, 1) + "%)" : "");
        List<String> lines = new ArrayList<>(List.of("# Total of all batches", "", "- " + total));
        if (!missing.isEmpty()) {
            lines.add("- No result (rerun or resume): " + String.join(", ", missing));
        }
        lines.addAll(List.of("", "| Batch | Resolved |", "|---|---|"));
        lines.addAll(rows);
        lines.addAll(List.of("", "## Errors and warnings", ""));
        if (problems.isEmpty()) {
            lines.add("- Errors: none");
        } else {
            problems.forEach(p -> lines.add("- " + p));
        }
        List<Map.Entry<String, Integer>> common = new ArrayList<>(logs.entrySet());
        common.sort(Map.Entry.<String, Integer>comparingByValue().reversed()); // stable: ties stay in first-seen order
        if (common.isEmpty()) {
            lines.add("- Warnings: none");
        } else {
            common.forEach(e -> lines.add("- " + e.getValue() + "x " + e.getKey()));
        }
        PyFmt.writeText(out, String.join("\n", lines) + "\n");
        return new Written(out, missing.isEmpty() && !batches.isEmpty());
    }

    /** The harness-bench total: the aggregate of the batches {@code <stamp>-bNN}; nothing without a scored batch. */
    public static Written writeAggregate(Path bench, String benchmark, String stamp) {
        Aggregate a = BenchIndex.aggregateBatches(bench, stamp);
        if (a == null) {
            return new Written(null, false);
        }
        List<String> links = new ArrayList<>();
        for (Path p : BenchIndex.batchSummaries(bench, stamp)) {
            String name = p.getParent().getFileName().toString();
            links.add("[" + name + "](" + name + "/summary.md)");
        }
        List<TaskRow> rows = new ArrayList<>();
        String levels = "base";
        String thinking = "unknown";
        for (Path p : BenchIndex.batchSummaries(bench, stamp)) {
            Optional<RunReport> r = RunReport.read(p.getParent());
            if (r.isPresent()) {
                rows.addAll(r.get().rows());
                levels = SummaryRenderer.levels(r.get().info());
                thinking = r.get().info().thinkingLevel();
            }
        }
        List<String> lines = new ArrayList<>(List.of("# " + benchmark + " run " + stamp + ": all batches", "",
                "- Batches: " + a.batches(), "- Status: " + a.status(), "- Passed: " + a.passed() + "/" + a.total(),
                "- Cost: " + PyFmt.cost(a.costUsd(), a.tokens(), 4) + " USD", "- Model: " + a.model(), "- Harness: " + a.harness(),
                "- Thinking level: " + thinking, "- Levels: " + levels));
        if (a.tokens() != null) {
            lines.add("- Tokens: " + a.tokens() + " total");
        }
        if (a.thinking() != null) {
            lines.add("- Thinking tokens: " + a.thinking() + " (part of output)");
        }
        lines.addAll(List.of("", "Per batch: " + String.join(", ", links)));
        if (!rows.isEmpty()) {
            lines.addAll(RunStats.lines(rows));
        }
        Path out = bench.resolve(stamp + "-total.md");
        PyFmt.writeText(out, String.join("\n", lines) + "\n");
        // every batch done: an inconsistent run is recorded too, marked so in the store
        return new Written(out, "final".equals(a.status()) || a.status().startsWith("inconsistent"));
    }

    /** Problems (summary flags, non-completed outcomes, failed tool calls, missing results) and log lines of one batch. */
    public static Findings findings(Path run) {
        String name = run.getFileName().toString();
        List<String> problems = new ArrayList<>();
        Map<String, Integer> logs = new LinkedHashMap<>();
        Path summary = run.resolve("summary.md");
        if (Files.exists(summary)) {
            for (String line : PyFmt.splitLines(PyFmt.readText(summary))) {
                Matcher m = SUMMARY_FLAGS.matcher(line);
                if (m.lookingAt() && Long.parseLong(m.group(2)) != 0) {
                    problems.add(name + ": " + m.group(1) + " = " + m.group(2));
                } else if (line.startsWith("- Setup errors:")) {
                    problems.add(name + ": " + line.substring(2));
                }
            }
        }
        for (Path inst : instances(run)) {
            String iname = inst.getFileName().toString();
            Path result = inst.resolve("jllm-result.json");
            if (Files.exists(result)) {
                JsonNode data;
                try {
                    data = RunReport.JSON.readTree(PyFmt.readText(result));
                } catch (IOException e) {
                    problems.add(name + " " + iname + ": unreadable jllm-result.json");
                    data = null;
                }
                if (data == null || !data.isObject()) {
                    data = RunReport.JSON.createObjectNode();
                }
                JsonNode outcome = data.get("outcome");
                if (outcome != null && !outcome.isNull() && !"completed".equals(outcome.asText(null))) {
                    problems.add(name + " " + iname + ": outcome " + PyFmt.str(outcome));
                }
                List<String> bad = new ArrayList<>();
                for (JsonNode t : data.path("toolCalls")) {
                    if (t.path("isError").asBoolean(false)) {
                        bad.add(t.has("name") ? PyFmt.str(t.get("name")) : "?");
                    }
                }
                if (!bad.isEmpty()) {
                    TreeSet<String> uniq = new TreeSet<>(PyFmt.CODE_POINT_ORDER);
                    uniq.addAll(bad);
                    problems.add(name + " " + iname + ": " + bad.size() + " failed tool call(s) (" + String.join(", ", uniq) + ")");
                }
            } else {
                problems.add(name + " " + iname + ": no jllm-result.json");
            }
            Path out = inst.resolve("cli-output.txt");
            if (Files.exists(out)) {
                for (String line : PyFmt.splitLines(PyFmt.readTextLenient(out))) {
                    Matcher m = LOG_LINE.matcher(line);
                    if (m.matches()) {
                        logs.merge(m.group(1) + " " + m.group(2).strip(), 1, Integer::sum);
                    }
                }
            }
        }
        return new Findings(problems, logs);
    }

    /** {@code trial-*}/instances/* of a batch folder, sorted by path. */
    private static List<Path> instances(Path run) {
        List<Path> out = new ArrayList<>();
        for (Path trial : BenchIndex.dirs(run)) {
            if (!trial.getFileName().toString().startsWith("trial-")) {
                continue;
            }
            Path inst = trial.resolve("instances");
            if (!Files.isDirectory(inst)) {
                continue;
            }
            try (Stream<Path> s = Files.list(inst)) {
                out.addAll(s.sorted(Comparator.comparing(p -> p.getFileName().toString(), PyFmt.CODE_POINT_ORDER)).toList());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return out;
    }
}
