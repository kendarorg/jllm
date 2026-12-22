package org.kendar.llm.evalrunner.store;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.evalrunner.report.MiniScore;
import org.kendar.llm.evalrunner.report.RunInfo;
import org.kendar.llm.evalrunner.report.RunReport;
import org.kendar.llm.evalrunner.report.RunStats;
import org.kendar.llm.evalrunner.report.TaskRow;
import org.kendar.llm.evalrunner.run.ReportJson;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Store lines from the raw output of a run (git-ignored, on this machine only):
 * <ul>
 *     <li>harness-bench and the jllm SWE-bench run: the {@code report} of {@code run.json} in
 *     {@code eval/results/<bench>/<stamp>} or in its batches {@code <stamp>-bNN};</li>
 *     <li>mini-SWE-agent and opencode: {@code score.json} and the trajectories of the batches
 *     {@code eval/results/{mini,opencode}/<stamp>/batch-NN};</li>
 *     <li>jllm-eval: {@code summary.json} and {@code run.json} of {@code eval/jllm-eval/eval-results/<model>/run-<stamp>}.</li>
 * </ul>
 */
public final class StoreImport {
    /** Where raw output may be: the only folders a delete removes anything from. */
    public static final List<String> RAW_ROOTS = List.of("eval/results", "eval/jllm-eval/eval-results");
    static final String RESULTS = "eval/results";
    static final String JLLM_EVAL_RESULTS = "eval/jllm-eval/eval-results";
    private static final Map<String, String> SWE_HARNESS = Map.of("swe", "jllm", "mini", "mini-swe-agent", "opencode", "opencode");
    private static final Set<String> BATCH_FOLDER_BENCHES = Set.of("mini", "opencode");
    private static final Pattern STAMP = Pattern.compile("^(\\d{4})(\\d{2})(\\d{2})-(\\d{2})(\\d{2})(\\d{2})");

    /** A run ready for {@link EvalStore#put}. */
    public record Imported(String eval, StoredRun run, List<StoredTask> tasks) {
    }

    private StoreImport() {
    }

    /** The eval of a results folder: harness-bench, or swe-bench for swe, mini and opencode. */
    public static String evalOf(String bench) {
        return SWE_HARNESS.containsKey(bench) ? "swe-bench" : bench;
    }

    /**
     * The run {@code stamp} of {@code eval/results/<bench>}: one folder, or its batches; empty when no batch has a
     * result yet.
     *
     * @param jobs the jobs that produced it
     */
    public static Optional<Imported> fromResults(Path repo, String bench, String stamp, List<String> jobs) {
        return BATCH_FOLDER_BENCHES.contains(bench) ? fromScores(repo, bench, stamp, jobs) : fromReports(repo, bench, stamp, jobs);
    }

    private static Optional<Imported> fromReports(Path repo, String bench, String stamp, List<String> jobs) {
        Path dir = repo.resolve(RESULTS).resolve(bench);
        List<Path> folders = new ArrayList<>();
        Optional<RunReport> single = RunReport.read(dir.resolve(stamp));
        if (single.isPresent()) {
            folders.add(dir.resolve(stamp));
        } else {
            Pattern batch = Pattern.compile("^" + Pattern.quote(stamp) + "-b\\d+$");
            folders.addAll(dirs(dir).stream().filter(p -> batch.matcher(p.getFileName().toString()).matches()).toList());
        }
        List<RunReport> reports = new ArrayList<>();
        for (Path f : folders) {
            RunReport.read(f).ifPresent(reports::add);
        }
        if (reports.isEmpty()) {
            return Optional.empty();
        }
        RunInfo first = reports.get(0).info();
        String status = "final";
        Set<String> commits = new LinkedHashSet<>();
        String date = first.date();
        Long duration = 0L;
        List<StoredTask> tasks = new ArrayList<>();
        boolean thinking = "harness-bench".equals(bench);
        for (RunReport r : reports) {
            RunInfo info = r.info();
            if ("final".equals(status) && !"final".equals(info.status())) {
                status = info.status();
            }
            if (!info.commit().isEmpty()) {
                commits.add(head(info.commit(), 12));
            }
            if (!info.date().isEmpty() && (date.isEmpty() || info.date().compareTo(date) < 0)) {
                date = info.date();
            }
            duration = duration == null || info.durationS() == null ? null : duration + info.durationS();
            for (TaskRow row : r.rows()) {
                tasks.add(task(stamp, row, thinking));
            }
        }
        if (reports.size() < folders.size() && "final".equals(status)) {
            status = "incomplete (" + reports.size() + "/" + folders.size() + " batches)";
        }
        List<String> differ = new ArrayList<>();
        for (RunReport r : reports.subList(1, reports.size())) {
            String d = batchDifference(first, r.info());
            if (d != null) {
                differ.add(r.info().runId() + ": " + d);
            }
        }
        if (!differ.isEmpty()) {
            status = "inconsistent (" + String.join("; ", differ) + ")";
        }
        JsonNode params = reports.size() == 1 ? first.params() : mergedParams(reports, tasks);
        List<String> raw = new ArrayList<>();
        folders.forEach(f -> raw.add(rel(repo, f)));
        if (single.isEmpty()) {
            Path plan = dir.resolve(stamp);
            if (Files.isDirectory(plan)) {
                raw.add(rel(repo, plan));
            }
            Path total = dir.resolve(stamp + "-total.md");
            if (Files.isRegularFile(total)) {
                raw.add(rel(repo, total));
            }
        }
        StoredRun run = new StoredRun(stamp, date, first.harness(), first.model(), List.copyOf(commits), status,
                first.label(), params, RunTotals.of(tasks, duration), raw, jobs, false, null);
        return Optional.of(new Imported(evalOf(bench), run, tasks));
    }

    /** Parameters that differ between the batches of one run by design: their tasks and how many ran at once. */
    private static final Set<String> PER_BATCH = Set.of("tasks", "instances", "workers", "score_workers");

    /**
     * What makes a batch a different run from the first batch: harness, model, label or a parameter other than
     * {@link #PER_BATCH}; null when nothing does.
     */
    static String batchDifference(RunInfo first, RunInfo other) {
        List<String> out = new ArrayList<>();
        if (!first.harness().equals(other.harness())) {
            out.add("harness " + other.harness() + " (first " + first.harness() + ")");
        }
        if (!first.model().equals(other.model())) {
            out.add("model " + other.model() + " (first " + first.model() + ")");
        }
        if (!first.label().equals(other.label())) {
            out.add("label " + other.label() + " (first " + first.label() + ")");
        }
        Set<String> keys = new TreeSet<>();
        first.params().fieldNames().forEachRemaining(keys::add);
        other.params().fieldNames().forEachRemaining(keys::add);
        for (String k : keys) {
            JsonNode a = first.params().get(k);
            JsonNode b = other.params().get(k);
            if (!PER_BATCH.contains(k) && !Objects.equals(a, b)) {
                out.add(k + " " + b + " (first " + a + ")");
            }
        }
        return out.isEmpty() ? null : String.join(", ", out);
    }

    /** The parameters of the first batch, with the per-batch ones for the whole run: task count, instances, workers. */
    private static JsonNode mergedParams(List<RunReport> reports, List<StoredTask> tasks) {
        ObjectNode p = reports.get(0).info().params().deepCopy();
        if (p.has("tasks")) {
            p.put("tasks", tasks.stream().map(StoredTask::task).distinct().count());
        }
        if (p.has("instances")) {
            Set<String> all = new LinkedHashSet<>();
            reports.forEach(r -> r.info().params().path("instances").forEach(x -> all.add(x.asText())));
            all.forEach(p.putArray("instances")::add);
        }
        for (String k : List.of("workers", "score_workers")) {
            Set<String> values = new LinkedHashSet<>();
            reports.forEach(r -> {
                JsonNode v = r.info().params().get(k);
                if (v != null && !v.isNull()) {
                    values.add(v.asText());
                }
            });
            if (values.size() > 1) {
                p.put(k, String.join(", ", values));
            }
        }
        return p;
    }

    static StoredTask task(String run, TaskRow r, boolean thinking) {
        String result = r.passed() == null ? StoredTask.ERROR : r.countedPass() ? StoredTask.PASS : StoredTask.FAIL;
        ObjectNode extra = StoreJson.JSON.createObjectNode();
        if (r.denied() != 0) {
            extra.put("denied", r.denied());
        }
        if (!r.overCap().isEmpty()) {
            r.overCap().forEach(extra.putArray("over_cap")::add);
        }
        if (r.error() != null && !r.error().isEmpty()) {
            extra.put("error", r.error());
        }
        if (r.patchBytes() != null) {
            extra.put("patch_bytes", r.patchBytes());
        }
        if (r.patchFiles() != null) {
            extra.put("patch_files", r.patchFiles());
        }
        if (thinking) {
            extra.put("level", RunStats.level(r));
            extra.put("thinking", r.thinking());
            if (r.thinkingSource() != null) {
                extra.put("thinking_source", r.thinkingSource());
            }
            extra.put("calls", r.calls());
            extra.put("calls_with_usage", r.callsWithUsage());
            if (r.harness() != null) {
                extra.set("harness_usage", ReportJson.harnessUsage(r.harness()));
            }
        }
        return new StoredTask(run, r.taskId(), (int) r.trial(), result, r.outcome(), (int) r.turns(), r.costUsd(),
                r.durationMs(), r.tokensIn(), r.tokensOut(), r.cacheRead(), r.cacheWrite(), null, null, extra);
    }

    private static Optional<Imported> fromScores(Path repo, String bench, String stamp, List<String> jobs) {
        Path run = repo.resolve(RESULTS).resolve(bench).resolve(stamp);
        List<Path> batches = dirs(run).stream().filter(p -> p.getFileName().toString().startsWith("batch-")).toList();
        List<StoredTask> tasks = new ArrayList<>();
        Set<String> models = new LinkedHashSet<>();
        JsonNode params = null;
        int scored = 0;
        for (Path b : batches) {
            Path f = b.resolve("score.json");
            if (!Files.isRegularFile(f)) {
                continue;
            }
            scored++;
            JsonNode score = readJson(f);
            models.add(score.path("model").asText(""));
            if (params == null) {
                ObjectNode p = StoreJson.JSON.createObjectNode();
                p.put("dataset", score.path("dataset").asText("")).put("split", score.path("split").asText(""));
                params = p;
            }
            Set<String> resolved = new LinkedHashSet<>();
            score.path("resolved").forEach(x -> resolved.add(x.asText()));
            for (JsonNode x : score.path("instances")) {
                String id = x.asText();
                Map<String, Long> tok = MiniScore.tokens(b.resolve(id).resolve(id + ".traj.json"));
                tasks.add(new StoredTask(stamp, id, 1, resolved.contains(id) ? StoredTask.PASS : StoredTask.FAIL, "", null,
                        null, null, tok.get("input"), tok.get("output"), tok.get("cache_read"), tok.get("cache_creation"),
                        null, null, null));
            }
        }
        if (scored == 0) {
            return Optional.empty();
        }
        String status = models.size() > 1 ? "inconsistent (models " + String.join(", ", models) + ")"
                : scored == batches.size() ? "final" : "incomplete (" + scored + "/" + batches.size() + " batches)";
        StoredRun r = new StoredRun(stamp, stampDate(stamp), SWE_HARNESS.get(bench), String.join(", ", models), List.of(),
                status, "Resolved", params, RunTotals.of(tasks, null), List.of(rel(repo, run)), jobs, false, null);
        return Optional.of(new Imported("swe-bench", r, tasks));
    }

    /**
     * A jllm-eval run folder ({@code summary.json} and {@code run.json}); empty without a summary.json.
     */
    public static Optional<Imported> fromJllmEval(Path repo, Path runDir, List<String> jobs) {
        Path summaryFile = runDir.resolve("summary.json");
        if (!Files.isRegularFile(summaryFile)) {
            return Optional.empty();
        }
        ObjectNode summary = (ObjectNode) readJson(summaryFile);
        JsonNode meta = Files.isRegularFile(runDir.resolve("run.json")) ? readJson(runDir.resolve("run.json"))
                : StoreJson.JSON.createObjectNode();
        ObjectNode run = summary.with("run");
        run.put("target", meta.path("targetType").asText("") + ":" + meta.path("targetName").asText(""));
        run.put("quantization", meta.path("quantization").asText(""));
        run.put("contextTokens", meta.path("contextTokens").asInt());
        run.put("commit", meta.path("build").path("commit").asText(""));
        run.put("dirty", meta.path("build").path("dirty").asBoolean());
        if (!run.hasNonNull("endTime")) {
            try {
                run.put("endTime", Files.getLastModifiedTime(summaryFile).toInstant().toString());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return Optional.of(fromJllmEvalSummary(summary, List.of(rel(repo, runDir)), jobs));
    }

    /**
     * A jllm-eval summary: the {@code summary.json} of a run with {@code target}, {@code commit}, {@code dirty} and
     * {@code endTime} in its {@code run} object.
     */
    public static Imported fromJllmEvalSummary(JsonNode summary, List<String> raw, List<String> jobs) {
        JsonNode r = summary.path("run");
        String folder = r.path("runFolder").asText("");
        Matcher m = STAMP.matcher(folder.startsWith("run-") ? folder.substring(4) : folder);
        if (!m.lookingAt()) {
            throw new IllegalArgumentException("jllm-eval run without a run-<stamp> folder name: '" + folder + "'");
        }
        String id = m.group(0);
        List<StoredTask> tasks = new ArrayList<>();
        for (JsonNode c : summary.path("cases")) {
            ObjectNode extra = StoreJson.JSON.createObjectNode();
            if (c.path("flaky").asBoolean(false)) {
                extra.put("flaky", true);
            }
            if (c.hasNonNull("toolCallsPerTrial")) {
                extra.put("tool_calls_per_trial", c.get("toolCallsPerTrial").asDouble());
            }
            int trials = c.path("trials").asInt(1);
            tasks.add(new StoredTask(id, c.path("key").asText(""), 1,
                    c.path("passed").asBoolean(false) ? StoredTask.PASS : StoredTask.FAIL, "", null, null, null, null,
                    null, null, null, trials, c.path("passes").asInt(c.path("passed").asBoolean(false) ? trials : 0), extra));
        }
        Long duration = seconds(r.path("startTime").asText(""), r.path("endTime").asText(""));
        RunTotals t = RunTotals.of(tasks, duration);
        JsonNode tok = summary.path("overall").path("tokens");
        if (tok.isObject()) {
            long in = tok.path("input").asLong(0);
            long out = tok.path("output").asLong(0);
            long read = tok.path("cacheRead").asLong(0);
            long write = tok.path("cacheWrite").asLong(0);
            long all = in + out + read + write;
            t = new RunTotals(t.tasks(), t.passed(), t.errors(), t.overCap(), t.costUsd(), all, in, out, read, write,
                    t.thinking(), t.durationS(), t.avgTaskS(), t.tasks() == 0 ? null : Math.floorDiv(all, t.tasks()));
        }
        ObjectNode params = StoreJson.JSON.createObjectNode();
        params.put("target", r.path("target").asText(""));
        params.put("judge", r.path("judgeType").asText("") + ":" + r.path("judgeModel").asText(""));
        params.put("self_graded", r.path("selfGraded").asBoolean(false));
        params.put("trials", r.path("trials").asInt(1));
        params.set("pass_k", r.path("passK"));
        params.put("context_tokens", r.path("contextTokens").asInt(0));
        params.put("quantization", r.path("quantization").asText(""));
        params.put("dirty", r.path("dirty").asBoolean(false));
        params.put("version", r.path("version").asText(""));
        String commit = r.path("commit").asText("");
        String date = r.path("startTime").asText("");
        StoredRun run = new StoredRun(id, date.isEmpty() ? stampDate(id) : head(date, 19), "jllm", r.path("model").asText(""),
                commit.isEmpty() || "unknown".equals(commit) ? List.of() : List.of(head(commit, 12)), "final", "Passed",
                params, t, raw, jobs, false, null);
        return new Imported("jllm-eval", run, tasks);
    }

    /**
     * The run again from its raw output, when all of it is on this machine.
     *
     * @return empty when the raw output is missing or holds no result
     */
    public static Optional<Imported> rebuild(Path repo, String eval, StoredRun run) {
        if (!rawPresent(repo, run)) {
            return Optional.empty();
        }
        if ("jllm-eval".equals(eval)) {
            return fromJllmEval(repo, repo.resolve(run.raw().get(0)), run.jobs());
        }
        String bench = Path.of(run.raw().get(0)).getName(2).toString(); // eval/results/<bench>/...
        return fromResults(repo, bench, run.id(), run.jobs());
    }

    /** Every raw path of the run exists here (a run without raw paths has none to rebuild from). */
    public static boolean rawPresent(Path repo, StoredRun run) {
        return !run.raw().isEmpty() && run.raw().stream().allMatch(p -> Files.exists(repo.resolve(p)));
    }

    /** The run folders {@code eval/jllm-eval/eval-results/<model>/run-<stamp>} with a summary.json. */
    public static List<Path> jllmEvalRuns(Path repo) {
        List<Path> out = new ArrayList<>();
        for (Path model : dirs(repo.resolve(JLLM_EVAL_RESULTS))) {
            for (Path run : dirs(model)) {
                String n = run.getFileName().toString();
                if (n.startsWith("run-") && Files.isRegularFile(run.resolve("summary.json"))) {
                    out.add(run);
                }
            }
        }
        return out;
    }

    private static Long seconds(String start, String end) {
        try {
            return start.isEmpty() || end.isEmpty() ? null : Duration.between(Instant.parse(start), Instant.parse(end)).toSeconds();
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /** {@code yyyy-MM-ddTHH:mm:ss} of a stamp; empty when it is none. */
    static String stampDate(String stamp) {
        Matcher m = STAMP.matcher(stamp);
        return m.lookingAt() ? m.group(1) + "-" + m.group(2) + "-" + m.group(3) + "T" + m.group(4) + ":" + m.group(5) + ":" + m.group(6) : "";
    }

    private static String head(String s, int n) {
        return s.length() <= n ? s : s.substring(0, n);
    }

    static String rel(Path repo, Path p) {
        return repo.toAbsolutePath().normalize().relativize(p.toAbsolutePath().normalize()).toString().replace('\\', '/');
    }

    private static List<Path> dirs(Path dir) {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(Files::isDirectory).sorted(Comparator.comparing(p -> p.getFileName().toString())).toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static JsonNode readJson(Path f) {
        try {
            return StoreJson.JSON.readTree(f.toFile());
        } catch (IOException e) {
            throw new UncheckedIOException("unreadable " + f, e);
        }
    }
}
