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

/** The batches {@code <stamp>-bNN} of a benchmark run and their aggregate, read from their summary.md. */
public final class BenchIndex {
    static final Pattern BATCH_ID = Pattern.compile("^(.+)-b(\\d+)$");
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
        List<String> differ = new ArrayList<>();
        if (models.size() > 1) {
            differ.add("models " + String.join(", ", models));
        }
        if (harnesses.size() > 1) {
            differ.add("harnesses " + String.join(", ", harnesses));
        }
        String status = !notFinal.isEmpty() ? "incomplete (" + String.join("; ", notFinal) + ")"
                : !differ.isEmpty() ? "inconsistent (" + String.join("; ", differ) + ")" : "final";
        return new Aggregate(dates.stream().min(PyFmt.CODE_POINT_ORDER).orElse(""), stamp, batches.size(),
                String.join(", ", models), String.join(", ", harnesses), status,
                passed, tasks, cost, hasTokens ? tok : null, thinking, hasDuration ? durationMs / 1000 : null,
                new ArrayList<>(commits),
                Files.isRegularFile(total) ? total.getFileName().toString()
                        : batches.get(0).getParent().getFileName() + "/summary.md");
    }
}
