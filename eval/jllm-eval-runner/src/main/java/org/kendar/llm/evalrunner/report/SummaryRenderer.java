package org.kendar.llm.evalrunner.report;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.AbstractMap.SimpleEntry;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/** The markdown {@code summary.md} of one run and its row in the benchmark index. */
public final class SummaryRenderer {
    static final List<String> SETUP_OUTCOMES = List.of("setup_error", "setup_failed");
    static final Comparator<TaskRow> TASK_ORDER = Comparator.comparing(TaskRow::taskId, PyFmt.CODE_POINT_ORDER)
            .thenComparingLong(TaskRow::trial);

    private SummaryRenderer() {
    }

    /** The words of a pass and of a fail in the task table, by headline label. */
    static String[] words(String label) {
        return switch (label) {
            case "Patch" -> new String[]{"patch", "empty"}; // before scoring: a non-empty patch is not a pass
            case "Resolved" -> new String[]{"resolved", "unresolved"};
            default -> new String[]{"pass", "fail"};
        };
    }

    public static String render(RunInfo info, List<TaskRow> rows) {
        Totals t = Totals.of(rows);
        Totals.TrialStats ts = Totals.TrialStats.of(rows);
        List<String> lines = new ArrayList<>(List.of(
                "# " + info.benchmark() + " run " + info.runId(),
                "",
                "- Status: " + info.status(),
                "- Date: " + info.date(),
                "- Model: " + info.model(),
                "- Harness: " + info.harness(),
                "- jllm commit: " + info.commit(),
                "- " + info.label() + ": " + t.passed() + "/" + t.tasks() + " (" + PyFmt.percent(t.passRate(), 1) + ")"));
        if (ts != null) {
            lines.add("- Mean " + info.label().toLowerCase(java.util.Locale.ROOT) + " over " + ts.k() + " trials: "
                    + PyFmt.percent(ts.mean(), 1));
            lines.add("- pass@" + ts.k() + ": " + PyFmt.percent(ts.passAtK(), 1) + "; pass^" + ts.k() + ": "
                    + PyFmt.percent(ts.passPowK(), 1));
        }
        lines.add("- Duration: " + PyFmt.duration(info.durationS()) + " (wall clock)");
        lines.add("- Cost: " + PyFmt.fixed(t.costUsd(), 4) + " USD (" + PyFmt.fixed(t.costPerTask(), 4) + " per task)");
        lines.add("- Tokens: " + t.tokens() + " total, " + t.tokensPerTask() + " per task (input " + t.tokensIn()
                + ", output " + t.tokensOut() + ", cache read " + t.cacheRead() + ", cache write " + t.cacheWrite() + ")");
        boolean measured = "harness-bench".equals(info.benchmark());
        if (measured) {
            lines.add("- Thinking tokens: " + t.thinking() + " (part of output)");
        }
        lines.add("- Over a cap (scored as failed): " + t.overCap());
        lines.add("- Not scored (errors): " + t.errors());
        List<TaskRow> bad = rows.stream().filter(r -> SETUP_OUTCOMES.contains(r.outcome())).sorted(TASK_ORDER).toList();
        if (!bad.isEmpty()) {
            List<String> items = new ArrayList<>();
            for (TaskRow r : bad) {
                items.add(r.taskId() + "#" + r.trial() + " (" + (r.error() == null || r.error().isEmpty() ? r.outcome() : r.error()) + ")");
            }
            lines.add("- Setup errors: " + String.join(", ", items));
        }
        lines.addAll(List.of("", "## Parameters", "", "| Parameter | Value |", "|---|---|"));
        List<Map.Entry<String, JsonNode>> params = new ArrayList<>();
        flat(info.params(), "", params);
        params.sort(Map.Entry.comparingByKey(PyFmt.CODE_POINT_ORDER));
        for (Map.Entry<String, JsonNode> p : params) {
            lines.add("| " + PyFmt.cell(p.getKey()) + " | " + PyFmt.cell(PyFmt.str(p.getValue())) + " |");
        }
        if (measured) {
            lines.addAll(RunStats.lines(rows));
        }
        lines.addAll(List.of("", "## Tasks", "",
                "| Task | Result | Outcome | Turns | Cost USD | Duration s | Patch | Denied | Note |"
                        + (measured ? " Tokens | Thinking | Thinking source |" : ""),
                "|---|---|---|---|---|---|---|---|---|" + (measured ? "---|---|---|" : "")));
        String[] w = words(info.label());
        boolean many = ts != null;
        for (TaskRow r : rows.stream().sorted(TASK_ORDER).toList()) {
            String result = r.passed() == null ? "error" : r.countedPass() ? w[0] : w[1];
            List<String> notes = new ArrayList<>(r.overCap());
            if (r.error() != null && !r.error().isEmpty()) {
                notes.add(r.error());
            }
            String patch = r.patchBytes() == null ? "" : r.patchBytes() + " B / " + (r.patchFiles() == null ? "None" : r.patchFiles()) + " files";
            String name = many ? r.taskId() + "#" + r.trial() : r.taskId();
            lines.add("| " + PyFmt.cell(name) + " | " + result + " | " + PyFmt.cell(r.outcome()) + " | " + r.turns() + " | "
                    + PyFmt.fixed(r.costUsd(), 4) + " | " + PyFmt.fixed(r.durationMs() / 1000.0, 0) + " | " + patch + " | "
                    + r.denied() + " | " + PyFmt.cell(String.join("; ", notes)) + " |"
                    + (measured ? " " + r.tokens() + " | " + r.thinking() + " | " + (r.thinkingSource() == null ? "-" : r.thinkingSource()) + " |" : ""));
        }
        return String.join("\n", lines) + "\n";
    }

    /** The row of a single run in {@code <bench>/index.md}. */
    public static String indexRow(RunInfo info, List<TaskRow> rows) {
        Totals t = Totals.of(rows);
        return "| " + head(info.date(), 10) + " | [" + PyFmt.cell(info.runId()) + "](" + info.runId() + "/summary.md) | "
                + PyFmt.cell(info.model()) + " | " + PyFmt.cell(info.harness()) + " | " + PyFmt.cell(info.status()) + " | "
                + t.passed() + "/" + t.tasks() + " | "
                + PyFmt.percent(t.passRate(), 1) + " | " + PyFmt.fixed(t.costUsd(), 2) + " | " + PyFmt.fixed(t.costPerTask(), 4)
                + " | " + PyFmt.human(t.tokens()) + " | " + PyFmt.human(t.tokensPerTask()) + " | "
                + ("harness-bench".equals(info.benchmark()) ? PyFmt.human(t.thinking()) : "-") + " | "
                + PyFmt.duration(info.durationS()) + " | " + PyFmt.cell(head(info.commit(), 12)) + " |";
    }

    /** {@code s[:n]} in code points. */
    static String head(String s, int n) {
        return s.codePointCount(0, s.length()) <= n ? s : s.substring(0, s.offsetByCodePoints(0, n));
    }

    private static void flat(JsonNode params, String prefix, List<Map.Entry<String, JsonNode>> out) {
        if (params == null || !params.isObject()) {
            return;
        }
        for (Iterator<Map.Entry<String, JsonNode>> it = params.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> e = it.next();
            String key = prefix + e.getKey();
            if (e.getValue().isObject() && !e.getValue().isEmpty()) {
                flat(e.getValue(), key + ".", out);
            } else {
                out.add(new SimpleEntry<>(key, e.getValue()));
            }
        }
    }
}
