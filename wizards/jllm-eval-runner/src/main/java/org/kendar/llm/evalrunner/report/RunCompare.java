package org.kendar.llm.evalrunner.report;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Runs compared task by task: which tasks fail in every run (a setup or environment cause) and which fail only in some
 * (a model or harness difference). Only the tasks present in every run are compared; runs of different level
 * combinations are marked as not comparable by pass rate.
 */
public final class RunCompare {

    private RunCompare() {
    }

    /**
     * The comparison of {@code runs} (run ids or the stamps of batched runs) under {@code benchDir}, as markdown.
     *
     * @throws IllegalArgumentException when fewer than two runs are given or one has no results
     */
    public static String render(Path benchDir, List<String> runs) {
        if (runs.size() < 2) {
            throw new IllegalArgumentException("choose at least two runs to compare");
        }
        List<String> labels = new ArrayList<>();
        List<String> levels = new ArrayList<>();
        List<Map<String, List<TaskRow>>> results = new ArrayList<>();
        TreeMap<String, Boolean> tasks = new TreeMap<>(PyFmt.CODE_POINT_ORDER);
        for (String run : runs) {
            List<Path> folders = new ArrayList<>();
            folders.add(benchDir.resolve(run));
            for (Path d : BenchIndex.dirs(benchDir)) {
                var m = BenchIndex.BATCH_ID.matcher(d.getFileName().toString());
                if (m.matches() && m.group(1).equals(run)) {
                    folders.add(d);
                }
            }
            Map<String, List<TaskRow>> byTask = new LinkedHashMap<>();
            RunInfo info = null;
            for (Path folder : folders) {
                var report = RunReport.read(folder);
                if (report.isPresent()) {
                    info = report.get().info();
                    for (TaskRow row : report.get().rows()) {
                        byTask.computeIfAbsent(row.taskId(), k -> new ArrayList<>()).add(row);
                        tasks.put(row.taskId(), true);
                    }
                }
            }
            if (info == null || byTask.isEmpty()) {
                throw new IllegalArgumentException("no results for run " + run);
            }
            labels.add(run + " (" + info.harness() + ", " + info.model() + ", " + SummaryRenderer.levels(info) + ")");
            levels.add(SummaryRenderer.levels(info));
            results.add(byTask);
        }
        List<String> everywhere = new ArrayList<>();
        List<String> some = new ArrayList<>();
        List<String> never = new ArrayList<>();
        List<String> partial = new ArrayList<>();
        List<String> table = new ArrayList<>();
        for (String task : tasks.keySet()) {
            if (results.stream().anyMatch(run -> !run.containsKey(task))) {
                partial.add(task);
                continue;
            }
            List<String> cells = new ArrayList<>();
            int failing = 0;
            for (Map<String, List<TaskRow>> run : results) {
                List<TaskRow> rows = run.get(task);
                long passed = rows.stream().filter(TaskRow::countedPass).count();
                if (passed == 0) {
                    failing++;
                }
                if (rows.size() > 1) {
                    cells.add(passed + "/" + rows.size());
                } else {
                    cells.add(rows.get(0).passed() == null ? "error" : passed == 1 ? "pass" : "fail");
                }
            }
            table.add("| " + PyFmt.cell(task) + " | " + String.join(" | ", cells) + " |");
            if (failing == results.size()) {
                everywhere.add(task);
            } else if (failing > 0) {
                some.add(task);
            } else {
                never.add(task);
            }
        }
        List<String> out = new ArrayList<>(List.of("# harness-bench: runs compared task by task", ""));
        labels.forEach(l -> out.add("- " + l));
        if (levels.stream().distinct().count() > 1) {
            out.addAll(List.of("", "The runs have different level combinations (" + String.join("; ", levels.stream().distinct().toList())
                    + "): their pass rates are not comparable. Only the tasks present in every run are compared."));
        }
        section(out, "Fail in every run (setup or environment)", everywhere);
        section(out, "Fail only in some runs (model or harness)", some);
        section(out, "Pass in every run", never);
        section(out, "Not in every run (not compared)", partial);
        out.addAll(List.of("", "## Tasks", "",
                "| Task | " + String.join(" | ", labels.stream().map(PyFmt::cell).toList()) + " |",
                "|---" + "|---".repeat(labels.size()) + "|"));
        out.addAll(table);
        return String.join("\n", out) + "\n";
    }

    private static void section(List<String> out, String title, List<String> tasks) {
        out.addAll(List.of("", "## " + title + ": " + tasks.size(), ""));
        if (tasks.isEmpty()) {
            out.add("none");
        }
        tasks.forEach(t -> out.add("- " + t));
    }

    /** Writes the comparison to {@code <benchDir>/_compare/<name>.md}; returns the file. */
    public static Path write(Path benchDir, List<String> runs, String name) {
        String text = render(benchDir, runs);
        Path out = benchDir.resolve("_compare").resolve(name + ".md");
        try {
            Files.createDirectories(out.getParent());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        PyFmt.writeText(out, text);
        return out;
    }
}
