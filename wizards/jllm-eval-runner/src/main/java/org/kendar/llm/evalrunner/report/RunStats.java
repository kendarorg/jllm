package org.kendar.llm.evalrunner.report;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import java.util.function.ToDoubleFunction;

/**
 * The statistics section of a harness-bench summary or batch total: total, average, minimum and maximum (with their
 * task) of every measurement, for all tasks, the passed ones and the failed ones. Task trials that never ran
 * (infrastructure or setup errors) are left out.
 */
public final class RunStats {

    /** Outcomes of task trials that never ran: left out of statistics and averages. */
    public static final List<String> NEVER_RAN = List.of("infrastructure_error", "setup_error", "setup_failed");

    private record Metric(String name, ToDoubleFunction<TaskRow> value, int decimals) {
    }

    private static final List<Metric> METRICS = List.of(
            new Metric("Duration s", r -> r.durationMs() / 1000.0, 0),
            new Metric("Tokens (thinking included)", TaskRow::tokens, 0),
            new Metric("Input tokens", TaskRow::tokensIn, 0),
            new Metric("Output tokens", TaskRow::tokensOut, 0),
            new Metric("Thinking tokens", TaskRow::thinking, 0),
            new Metric("Cache read tokens", TaskRow::cacheRead, 0),
            new Metric("Cache write tokens", TaskRow::cacheWrite, 0),
            new Metric("Turns", TaskRow::turns, 0),
            new Metric("Cost USD", TaskRow::costUsd, 4));

    private RunStats() {
    }

    /** The level of a harness-bench row: rows from before the levels are {@code base}. */
    public static String level(TaskRow r) {
        return r.level() == null ? "base" : r.level();
    }

    /** The levels of the rows, in their order (base, lev1, lev2). */
    static List<String> levels(List<TaskRow> rows) {
        return rows.stream().map(RunStats::level).distinct().sorted().toList();
    }

    /**
     * The markdown lines, starting with an empty line and the section heading; rows of more than one level also get the
     * pass rate and the statistics of each level.
     */
    public static List<String> lines(List<TaskRow> rows) {
        List<TaskRow> ran = rows.stream().filter(r -> !NEVER_RAN.contains(r.outcome())).sorted(SummaryRenderer.TASK_ORDER).toList();
        boolean many = rows.stream().anyMatch(r -> r.trial() > 1);
        List<String> out = new ArrayList<>(List.of("", "## Statistics"));
        group(out, "All tasks", ran, r -> true, many);
        group(out, "Passed tasks", ran, TaskRow::countedPass, many);
        group(out, "Failed tasks", ran, r -> Boolean.FALSE.equals(r.passed()) || (Boolean.TRUE.equals(r.passed()) && !r.countedPass()), many);
        List<String> levels = levels(rows);
        if (levels.size() > 1) {
            for (String level : levels) {
                List<TaskRow> of = rows.stream().filter(r -> level.equals(level(r))).toList();
                Totals t = Totals.of(of);
                out.addAll(List.of("", "### Level " + level, "", "Passed: " + t.passed() + "/" + t.tasks() + " ("
                        + PyFmt.percent(t.passRate(), 1) + "); not scored (errors): " + t.errors()));
                group(out, "Level " + level + ": all tasks", ran.stream().filter(r -> level.equals(level(r))).toList(), r -> true, many);
            }
        }
        long reported = count(ran, "reported");
        long counted = count(ran, "counted");
        long estimated = count(ran, "estimated");
        long calls = ran.stream().mapToLong(TaskRow::calls).sum();
        long withUsage = ran.stream().mapToLong(TaskRow::callsWithUsage).sum();
        out.addAll(List.of("", "Thinking sources: " + reported + " tasks reported, " + counted + " counted, " + estimated
                + " estimated. Model calls with usage data: " + (calls == 0 ? "no calls recorded"
                : withUsage + "/" + calls + " (" + PyFmt.percent((double) withUsage / calls, 1) + ")")));
        return out;
    }

    private static long count(List<TaskRow> rows, String source) {
        return rows.stream().filter(r -> source.equals(r.thinkingSource())).count();
    }

    private static void group(List<String> out, String title, List<TaskRow> ran, Predicate<TaskRow> which, boolean many) {
        List<TaskRow> rows = ran.stream().filter(which).toList();
        out.addAll(List.of("", (title.startsWith("Level ") ? "#### " : "### ") + title, ""));
        if (rows.isEmpty()) {
            out.add("none");
            return;
        }
        out.add("| Measure | Tasks | Total | Average | Minimum | Maximum |");
        out.add("|---|---|---|---|---|---|");
        for (Metric m : METRICS) {
            double total = 0;
            TaskRow min = rows.get(0);
            TaskRow max = rows.get(0);
            for (TaskRow r : rows) {
                double v = m.value().applyAsDouble(r);
                total += v;
                if (v < m.value().applyAsDouble(min)) {
                    min = r;
                }
                if (v > m.value().applyAsDouble(max)) {
                    max = r;
                }
            }
            int d = m.decimals();
            out.add("| " + m.name() + " | " + rows.size() + " | " + PyFmt.fixed(total, d) + " | " + PyFmt.fixed(total / rows.size(), d)
                    + " | " + extreme(m, min, many) + " | " + extreme(m, max, many) + " |");
        }
    }

    private static String extreme(Metric m, TaskRow r, boolean many) {
        return PyFmt.fixed(m.value().applyAsDouble(r), m.decimals()) + " (" + PyFmt.cell(many ? r.taskId() + "#" + r.trial() : r.taskId()) + ")";
    }
}
