package org.kendar.llm.evalrunner.report;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The main index {@code eval/index.md} (one row per full run of every harness, newest first) and the append-only
 * {@code eval/results.json}.
 *
 * <p>Sources under {@code eval/results/}: every {@code <bench>/index.md} (jllm-swe, harness-bench: already one row per
 * run) and the batch folders {@code mini/<stamp>/batch-NN} and {@code opencode/<stamp>/batch-NN}, collapsed here.
 */
public final class MainIndex {
    /** Harness name by results folder; other folders keep their name. */
    public static final Map<String, String> HARNESS = Map.of("swe", "jllm", "mini", "mini-swe-agent", "opencode", "opencode");
    /** Results folders made of {@code <stamp>/batch-NN} batch folders, scored by the official SWE-bench harness. */
    public static final Set<String> BATCH_FOLDER_BENCHES = Set.of("mini", "opencode");
    static final String HEADER =
            "| Date | Bench | Run | Model | Harness | Status | Passed | Pass rate | Cost USD | Cost/task | Tokens | Tokens/task | Commit |\n"
                    + "|---|---|---|---|---|---|---|---|---|---|---|---|---|\n";
    private static final Pattern LINK = Pattern.compile("\\]\\(([^)]+)\\)");
    private static final Pattern RUN_KEY = Pattern.compile("^\\[([^\\]]+)\\].*$");
    private static final Pattern MINI_RESOLVED = Pattern.compile("^- Resolved: (\\d+)/(\\d+)", Pattern.MULTILINE | Pattern.UNIX_LINES);
    private static final Pattern MINI_TOKENS = Pattern.compile("^- Tokens: (\\d+) total", Pattern.MULTILINE | Pattern.UNIX_LINES);
    private static final Pattern MINI_MODEL = Pattern.compile("^- Model: (.+)$", Pattern.MULTILINE | Pattern.UNIX_LINES);
    private static final Pattern STAMP_DATE = Pattern.compile("^(\\d{4})(\\d{2})(\\d{2})");
    private static final Pattern STAMP_DIR = Pattern.compile("^[0-9].*-[0-9].*$");

    private MainIndex() {
    }

    public static String harness(String bench) {
        return HARNESS.getOrDefault(bench, bench);
    }

    static List<String> cells(String line) {
        String s = line.strip();
        int a = 0;
        int b = s.length();
        while (a < b && s.charAt(a) == '|') {
            a++;
        }
        while (b > a && s.charAt(b - 1) == '|') {
            b--;
        }
        List<String> out = new ArrayList<>();
        for (String c : s.substring(a, b).split(" \\| ", -1)) {
            out.add(c.strip());
        }
        return out;
    }

    /** Rows of {@code <bench>/index.md} with the bench column added, without the thinking and duration columns. */
    static List<List<String>> indexRows(Path results, String bench) {
        Path index = results.resolve(bench).resolve("index.md");
        List<List<String>> out = new ArrayList<>();
        if (!Files.isRegularFile(index)) {
            return out;
        }
        for (String line : PyFmt.splitLines(PyFmt.readText(index))) {
            if (!(line.startsWith("| 2") && line.contains("]("))) {
                continue;
            }
            List<String> c = new ArrayList<>(cells(BenchIndex.withCurrentCells(line)));
            if (c.size() != 14) {
                continue;
            }
            c.remove(12);
            c.remove(11);
            c.set(1, LINK.matcher(c.get(1)).replaceAll(m -> Matcher.quoteReplacement("](results/" + bench + "/" + m.group(1) + ")")));
            c.add(1, bench);
            out.add(c);
        }
        return out;
    }

    /** The aggregate of the batches {@code batch-NN} of one mini-SWE-agent / opencode run folder, or null without a scored batch. */
    public static Aggregate aggregateMini(Path run) {
        List<Path> batches = BenchIndex.dirs(run).stream().filter(p -> p.getFileName().toString().startsWith("batch-")).toList();
        long passed = 0;
        long tasks = 0;
        long tok = 0;
        int done = 0;
        Set<String> models = new LinkedHashSet<>();
        for (Path b : batches) {
            Path f = b.resolve("summary.md");
            String text = Files.isRegularFile(f) ? PyFmt.readText(f) : "";
            Matcher m = BenchIndex.field(text, MINI_RESOLVED);
            if (m == null) {
                continue;
            }
            done++;
            passed += Long.parseLong(m.group(1));
            tasks += Long.parseLong(m.group(2));
            Matcher t = BenchIndex.field(text, MINI_TOKENS);
            if (t != null) {
                tok += Long.parseLong(t.group(1));
            }
            Matcher mo = BenchIndex.field(text, MINI_MODEL);
            if (mo != null) {
                models.add(mo.group(1).strip());
            }
        }
        if (tasks == 0) {
            return null;
        }
        String name = run.getFileName().toString();
        Matcher d = STAMP_DATE.matcher(name);
        String date = d.lookingAt() ? d.group(1) + "-" + d.group(2) + "-" + d.group(3) : "";
        String bench = run.getParent().getFileName().toString();
        return new Aggregate(date, name, done, String.join(", ", models), harness(bench),
                done == batches.size() ? "final" : "incomplete (" + done + "/" + batches.size() + " batches)",
                passed, tasks, null, tok, null, null, List.of(),
                "results/" + bench + "/" + name + "/" + batches.get(0).getFileName() + "/summary.md");
    }

    static List<List<String>> batchFolderRows(Path results, String bench) {
        List<List<String>> out = new ArrayList<>();
        for (Path run : BenchIndex.dirs(results.resolve(bench))) {
            if (!STAMP_DIR.matcher(run.getFileName().toString()).matches()) {
                continue;
            }
            Aggregate a = aggregateMini(run);
            if (a == null) {
                continue;
            }
            long n = a.passed();
            long tasks = a.total();
            long tok = a.tokens();
            out.add(new ArrayList<>(List.of(a.date(), bench, "[" + a.run() + "](" + a.link() + ") (" + a.batches() + " batches)",
                    a.model(), a.harness(), a.status(), n + "/" + tasks, PyFmt.percent((double) n / tasks, 1), "-", "-", PyFmt.human(tok),
                    PyFmt.human(Math.floorDiv(tok, tasks)), "-")));
        }
        return out;
    }

    /** Appends the aggregate of one finished run as a JSON line to {@code <results>/../results.json}; returns the file. */
    public static Path appendResult(Path results, String bench, Aggregate agg) {
        long total = agg.total();
        Long tok = agg.tokens();
        Double cost = agg.costUsd();
        Map<String, Object> rec = new LinkedHashMap<>();
        rec.put("date", agg.date());
        rec.put("bench", bench);
        rec.put("harness", agg.harness());
        rec.put("run", agg.run());
        rec.put("model", agg.model());
        rec.put("status", agg.status());
        rec.put("passed", agg.passed());
        rec.put("total", total);
        rec.put("pass_rate", total != 0 ? PyFmt.round((double) agg.passed() / total, 4) : null);
        rec.put("cost_usd", cost == null ? null : PyFmt.round(cost, 4));
        rec.put("cost_per_task", cost == null || total == 0 ? null : PyFmt.round(cost / total, 6));
        rec.put("tokens", tok);
        rec.put("tokens_per_task", tok == null || total == 0 ? null : Math.floorDiv(tok, total));
        rec.put("thinking_tokens", agg.thinking());
        rec.put("duration_s", agg.durationS());
        rec.put("duration_s_per_task", agg.durationS() == null || total == 0 ? null : Math.floorDiv(agg.durationS(), total));
        rec.put("commits", agg.commits());
        Path out = results.getParent().resolve("results.json");
        try {
            Files.writeString(out, PyFmt.json(rec, true) + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out;
    }

    /** The results folder of a record's or an old row's harness value. */
    static String benchOf(String harness) {
        for (Map.Entry<String, String> e : HARNESS.entrySet()) {
            if (e.getValue().equals(harness)) {
                return e.getKey();
            }
        }
        return harness;
    }

    /** (bench, run) of every line of {@code eval/results.json}. */
    static Set<String> recorded(Path results) {
        Path f = results.getParent().resolve("results.json");
        Set<String> out = new HashSet<>();
        if (!Files.isRegularFile(f)) {
            return out;
        }
        for (String line : PyFmt.splitLines(PyFmt.readText(f))) {
            try {
                var rec = RunReport.JSON.readTree(line);
                if (rec != null && rec.isObject()) {
                    String bench = rec.hasNonNull("bench") ? rec.get("bench").asText() : benchOf(PyFmt.str(rec.get("harness")));
                    out.add(key(bench, PyFmt.str(rec.get("run"))));
                }
            } catch (IOException e) {
                // not a JSON line: skipped
            }
        }
        return out;
    }

    static String key(String bench, String run) {
        return bench + "\u0000" + run;
    }

    private static String runKey(List<String> row) {
        return key(row.get(1), RUN_KEY.matcher(row.get(2)).replaceAll("$1"));
    }

    /** Rows already in {@code out} that no source regenerates (added by hand, or their results are gone): they stay. */
    static List<List<String>> keptRows(Path out, List<List<String>> generated) {
        if (!Files.isRegularFile(out)) {
            return List.of();
        }
        Set<String> have = new HashSet<>();
        generated.forEach(r -> have.add(runKey(r)));
        List<List<String>> kept = new ArrayList<>();
        for (String line : PyFmt.splitLines(PyFmt.readText(out))) {
            if (line.startsWith("| 2") && line.contains("](")) {
                List<String> c = cells(line);
                if (c.size() == 12) { // a row from before the Harness column: the second cell was the harness
                    c = new ArrayList<>(c);
                    String model = c.get(3);
                    String harness = "harness-bench".equals(c.get(1)) ? HarnessName.of(model) : c.get(1);
                    c.set(1, benchOf(c.get(1)));
                    c.set(3, HarnessName.model(model));
                    c.add(4, harness);
                }
                if (c.size() == 13 && !have.contains(runKey(c))) {
                    kept.add(c);
                }
            }
        }
        return kept;
    }

    /** Rebuilds {@code <results>/../index.md} from the per-harness results; returns it. */
    public static Path write(Path results) {
        return write(results, results.getParent().resolve("index.md"));
    }

    /** Rebuilds {@code out} from the per-harness results; the hand-written {@code ## Notes} section at the end stays. */
    public static Path write(Path results, Path out) {
        List<List<String>> rows = new ArrayList<>();
        for (Path b : BenchIndex.dirs(results)) {
            String bench = b.getFileName().toString();
            if (bench.startsWith("_")) {
                continue;
            }
            rows.addAll(BATCH_FOLDER_BENCHES.contains(bench) ? batchFolderRows(results, bench) : indexRows(results, bench));
        }
        rows.addAll(keptRows(out, rows));
        Comparator<List<String>> order = Comparator.<List<String>, String>comparing(r -> r.get(0), PyFmt.CODE_POINT_ORDER)
                .thenComparing(r -> r.get(2), PyFmt.CODE_POINT_ORDER);
        rows.sort(order.reversed());
        StringBuilder body = new StringBuilder();
        rows.forEach(r -> body.append("| ").append(String.join(" | ", r)).append(" |\n"));
        String notes = "";
        if (Files.isRegularFile(out)) {
            String text = PyFmt.readText(out);
            int i = text.indexOf("\n## Notes");
            if (i >= 0) {
                notes = stripTrailingNewlines(text.substring(i)) + "\n";
            }
        }
        PyFmt.writeText(out, "# eval runs\n\nOne row per full run of every harness, newest first.\n\n" + HEADER + body + notes);
        return out;
    }

    private static String stripTrailingNewlines(String s) {
        int e = s.length();
        while (e > 0 && s.charAt(e - 1) == '\n') {
            e--;
        }
        return s.substring(0, e);
    }
}
