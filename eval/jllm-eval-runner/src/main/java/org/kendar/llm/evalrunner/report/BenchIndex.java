package org.kendar.llm.evalrunner.report;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The history index {@code <results>/<bench>/index.md} of a benchmark: one row per run, newest first; the batches
 * {@code <stamp>-bNN} of one run are one row.
 */
public final class BenchIndex {
    public static final String INDEX_HEADER =
            "| Date | Run | Model | Harness | Status | Passed | Pass rate | Cost USD | Cost/task | Tokens | Tokens/task | Thinking | Duration | jllm commit |\n"
                    + "|---|---|---|---|---|---|---|---|---|---|---|---|---|---|\n";
    static final Pattern BATCH_ID = Pattern.compile("^(.+)-b(\\d+)$");
    private static final Pattern ROW_ID = Pattern.compile("^\\| [^|]*\\| \\[([^\\]]+)\\]\\(");
    private static final int FLAGS = Pattern.MULTILINE | Pattern.UNIX_LINES;
    static final Pattern RESULT = Pattern.compile("^- (?:Passed|Resolved|Patch): (\\d+)/(\\d+)", FLAGS);
    static final Pattern STATUS = Pattern.compile("^- Status: (.+)$", FLAGS);
    private static final Pattern COST = Pattern.compile("^- Cost: ([\\d.]+) USD", FLAGS);
    private static final Pattern TOKENS = Pattern.compile("^- Tokens: (\\d+) total", FLAGS);
    private static final Pattern DATE = Pattern.compile("^- Date: (\\S+)", FLAGS);
    private static final Pattern MODEL = Pattern.compile("^- Model: (.+)$", FLAGS);
    private static final Pattern HARNESS = Pattern.compile("^- Harness: (.+)$", FLAGS);
    private static final Pattern THINKING = Pattern.compile("^- Thinking tokens: (\\d+)", FLAGS);
    private static final Pattern COMMIT = Pattern.compile("^- jllm commit: (\\S+)", FLAGS);

    private BenchIndex() {
    }

    /** The batch folders {@code <stamp>-bN...} of a run that hold a summary.md, sorted by name. */
    static List<Path> batchSummaries(Path bench, String stamp) {
        List<Path> out = new ArrayList<>();
        for (Path d : dirs(bench)) {
            String n = d.getFileName().toString();
            String prefix = stamp + "-b";
            if (n.startsWith(prefix) && n.length() > prefix.length() && isDigit(n.charAt(prefix.length()))
                    && Files.isRegularFile(d.resolve("summary.md"))) {
                out.add(d.resolve("summary.md"));
            }
        }
        return out;
    }

    /** The sub-folders of {@code dir} sorted by name; none when it is not a folder. */
    static List<Path> dirs(Path dir) {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(Files::isDirectory)
                    .sorted(Comparator.comparing(p -> p.getFileName().toString(), PyFmt.CODE_POINT_ORDER)).toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    static Matcher field(String text, Pattern p) {
        Matcher m = p.matcher(text);
        return m.find() ? m : null;
    }

    static String rowId(String line) {
        Matcher m = ROW_ID.matcher(line);
        return m.lookingAt() ? m.group(1) : null;
    }

    /** Tokens of a run folder summed from the {@code usage} of its {@code jllm-result.json} files; null without any. */
    static Long usageTokens(Path run) {
        long total = 0;
        boolean found = false;
        for (Path trial : dirs(run)) {
            if (!trial.getFileName().toString().startsWith("trial-")) {
                continue;
            }
            for (Path inst : dirs(trial.resolve("instances"))) {
                Path f = inst.resolve("jllm-result.json");
                if (!Files.isRegularFile(f)) {
                    continue;
                }
                JsonNode u;
                try {
                    u = RunReport.JSON.readTree(f.toFile()).path("usage");
                } catch (IOException | RuntimeException e) {
                    continue;
                }
                for (String k : List.of("input", "output", "cacheRead", "cacheCreation")) {
                    total += u.path(k).asLong(0);
                }
                found = true;
            }
        }
        return found ? total : null;
    }

    /** The aggregate of all the batches {@code <stamp>-bNN} found on disk (read from their summary.md), or null. */
    public static Aggregate aggregateBatches(Path bench, String stamp) {
        List<Path> batches = batchSummaries(bench, stamp);
        long passed = 0;
        long tasks = 0;
        boolean hasTokens = false;
        double cost = 0.0;
        long tok = 0;
        Long thinking = null;
        long durationMs = 0;
        boolean hasDuration = false;
        Set<String> harnesses = new LinkedHashSet<>();
        List<String> dates = new ArrayList<>();
        Set<String> models = new LinkedHashSet<>();
        Set<String> commits = new LinkedHashSet<>();
        Set<String> notFinal = new LinkedHashSet<>();
        for (Path p : batches) {
            String t = PyFmt.readText(p);
            Matcher m = field(t, RESULT);
            if (m == null) {
                notFinal.add("running");
                continue;
            }
            passed += Long.parseLong(m.group(1));
            tasks += Long.parseLong(m.group(2));
            Matcher c = field(t, COST);
            if (c != null) {
                cost += Double.parseDouble(c.group(1));
            }
            Matcher k = field(t, TOKENS);
            Long n;
            if (k != null) {
                tok += Long.parseLong(k.group(1));
                hasTokens = true;
            } else if ((n = usageTokens(p.getParent())) != null) { // a summary from before the Tokens line
                tok += n;
                hasTokens = true;
            }
            Matcher d = field(t, DATE);
            if (d != null) {
                dates.add(SummaryRenderer.head(d.group(1), 10));
            }
            Matcher mo = field(t, MODEL);
            if (mo != null) {
                String model = mo.group(1).strip();
                models.add(HarnessName.model(model));
                Matcher h = field(t, HARNESS);
                harnesses.add(h != null ? h.group(1).strip() : HarnessName.of(model));
            }
            Matcher th = field(t, THINKING);
            if (th != null) {
                thinking = (thinking == null ? 0 : thinking) + Long.parseLong(th.group(1));
            }
            var report = RunReport.read(p.getParent());
            if (report.isPresent()) {
                for (TaskRow row : report.get().rows()) {
                    durationMs += row.durationMs();
                    hasDuration = true;
                }
            }
            Matcher co = field(t, COMMIT);
            if (co != null) {
                commits.add(SummaryRenderer.head(co.group(1), 12));
            }
            Matcher s = field(t, STATUS);
            if (s != null && !s.group(1).startsWith("final")) {
                notFinal.add(s.group(1).strip());
            }
        }
        if (tasks == 0) {
            return null;
        }
        Path total = bench.resolve(stamp + "-total.md");
        return new Aggregate(dates.stream().min(PyFmt.CODE_POINT_ORDER).orElse(""), stamp, batches.size(),
                String.join(", ", models), String.join(", ", harnesses), notFinal.isEmpty() ? "final" : "incomplete (" + String.join("; ", notFinal) + ")",
                passed, tasks, cost, hasTokens ? tok : null, thinking, hasDuration ? durationMs / 1000 : null,
                new ArrayList<>(commits),
                Files.isRegularFile(total) ? total.getFileName().toString()
                        : batches.get(0).getParent().getFileName() + "/summary.md");
    }

    /** One index row for all the batches {@code <stamp>-bNN} found on disk, or null. */
    static String collapsedRow(Path bench, String stamp) {
        Aggregate a = aggregateBatches(bench, stamp);
        if (a == null) {
            return null;
        }
        long n = a.passed();
        long tasks = a.total();
        Long tok = a.tokens();
        return "| " + a.date() + " | [" + PyFmt.cell(stamp) + "](" + a.link() + ") (" + a.batches() + " batches) | "
                + PyFmt.cell(a.model()) + " | " + PyFmt.cell(a.harness()) + " | " + PyFmt.cell(a.status()) + " | " + n + "/" + tasks + " | "
                + PyFmt.percent((double) n / tasks, 1) + " | " + PyFmt.fixed(a.costUsd(), 2) + " | "
                + PyFmt.fixed(a.costUsd() / tasks, 4) + " | " + (tok != null ? PyFmt.human(tok) : "-") + " | "
                + (tok != null ? PyFmt.human(Math.floorDiv(tok, tasks)) : "-") + " | "
                + (a.thinking() != null ? PyFmt.human(a.thinking()) : "-") + " | - | "
                + PyFmt.cell(String.join(", ", a.commits())) + " |";
    }

    /**
     * A row in the current columns: an index written before the Tokens, Duration or Harness and Thinking columns gets
     * dashes in them, and its harness from the model name when that has one.
     */
    static String withCurrentCells(String line) {
        List<String> cells = new ArrayList<>(List.of(line.split(" \\| ", -1)));
        if (cells.size() == 9) {
            cells.addAll(8, List.of("-", "-"));
        }
        if (cells.size() == 11) {
            cells.add(10, "-");
        }
        if (cells.size() == 12) {
            String model = cells.get(2);
            String harness = HarnessName.model(model).equals(model) ? "-" : HarnessName.of(model);
            cells.set(2, HarnessName.model(model));
            cells.add(3, harness);
            cells.add(11, "-");
        }
        return String.join(" | ", cells);
    }

    /**
     * Rewrites {@code index}: drops the row of {@code marker}, collapses the batch rows ({@code <stamp>-bNN}) into one
     * row per stamp, adds {@code row}; newest first.
     */
    static void upsert(Path index, String benchmark, String marker, String stamp, String row) {
        Set<String> stamps = new LinkedHashSet<>();
        if (stamp != null) {
            stamps.add(stamp);
        }
        List<String> kept = new ArrayList<>();
        if (Files.isRegularFile(index)) {
            for (String line : PyFmt.splitLines(PyFmt.readText(index))) {
                if (line.startsWith("| ") && line.contains("](") && !line.contains(marker)) {
                    String rid = rowId(line);
                    Matcher b = rid == null ? null : BATCH_ID.matcher(rid);
                    if (b != null && b.matches()) {
                        stamps.add(b.group(1)); // legacy per-batch row: collapsed below
                    } else {
                        kept.add(withCurrentCells(line));
                    }
                }
            }
        }
        List<String> existing = new ArrayList<>();
        for (String line : kept) {
            if (!stamps.contains(rowId(line))) {
                existing.add(line);
            }
        }
        for (String st : stamps) {
            String collapsed = collapsedRow(index.getParent(), st);
            if (collapsed != null) {
                existing.add(collapsed);
            }
        }
        if (row != null) {
            existing.add(row);
        }
        Comparator<String> key = Comparator.<String, String>comparing(l -> l.split("\\|", -1)[1].strip(), PyFmt.CODE_POINT_ORDER)
                .thenComparing(PyFmt.CODE_POINT_ORDER);
        existing.sort(key.reversed());
        PyFmt.writeText(index, "# " + benchmark + " runs\n\n" + INDEX_HEADER + String.join("\n", existing) + "\n");
    }

    /** Inserts or replaces the row of the single run {@code info.runId()} (not a batch: see {@link #finishBatches}). */
    public static void updateIndex(Path index, RunInfo info, List<TaskRow> rows) {
        upsert(index, info.benchmark(), "[" + info.runId() + "](", null, SummaryRenderer.indexRow(info, rows));
    }

    /** Writes the one collapsed row of the batches {@code <stamp>-bNN} into {@code bench/index.md}. */
    public static void finishBatches(Path bench, String benchmark, String stamp) {
        upsert(bench.resolve("index.md"), benchmark, "[" + stamp + "](", stamp, null);
    }
}
