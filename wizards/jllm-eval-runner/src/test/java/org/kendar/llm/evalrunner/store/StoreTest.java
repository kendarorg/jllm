package org.kendar.llm.evalrunner.store;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.evalrunner.report.RunInfo;
import org.kendar.llm.evalrunner.report.RunReport;
import org.kendar.llm.evalrunner.report.TaskRow;
import org.kendar.llm.evalrunner.run.ReportJson;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StoreTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path repo;

    private StoreService service() {
        return new StoreService(repo);
    }

    private static StoredTask task(String run, String id, String result) {
        return new StoredTask(run, id, 1, result, "completed", 3, 0.01, 1000L, 10L, 20L, 30L, 40L, null, null, null);
    }

    private static StoreImport.Imported run(String eval, String id, String harness, String model, List<String> raw,
                                             List<String> jobs, StoredTask... tasks) {
        List<StoredTask> list = List.of(tasks);
        StoredRun r = new StoredRun(id, id.substring(0, 4) + "-" + id.substring(4, 6) + "-" + id.substring(6, 8) + "T10:00:00",
                harness, model, List.of("abc123def456"), "final", "Passed", null, RunTotals.of(list, 60L), raw, jobs, false, null);
        return new StoreImport.Imported(eval, r, list);
    }

    private String read(String relative) throws IOException {
        return Files.readString(repo.resolve(relative), StandardCharsets.UTF_8);
    }

    @Test
    void halvesComeFromTheStampElseTheDate() {
        assertEquals("2026A", EvalStore.half("20260630-235959", ""));
        assertEquals("2026B", EvalStore.half("20260701-000000", ""));
        assertEquals("2025B", EvalStore.half("x", "2025-12-09T10:00:00"));
        assertThrows(IllegalArgumentException.class, () -> EvalStore.half("x", ""));
    }

    @Test
    void runsAndTasksGoToTheirFilesAndAreReplacedWhole() throws IOException {
        StoreService s = service();
        assertTrue(s.record(run("harness-bench", "20261215-094542", "jllm", "m", List.of(), List.of("j1"),
                task("20261215-094542", "t1", "pass"), task("20261215-094542", "t2", "fail"))));
        assertTrue(s.record(run("harness-bench", "20260301-100000", "jllm", "m", List.of(), List.of(),
                task("20260301-100000", "t1", "fail"))));
        assertTrue(Files.isRegularFile(repo.resolve("eval/data/2026B.harness-bench.detail.jsonl")));
        assertTrue(Files.isRegularFile(repo.resolve("eval/data/2026A.harness-bench.detail.jsonl")));
        List<String> runs = Files.readAllLines(repo.resolve("eval/data/harness-bench.jsonl"));
        assertEquals("{\"type\":\"meta\",\"eval\":\"harness-bench\",\"next_note\":1}", runs.get(0));
        assertEquals(3, runs.size());
        assertTrue(runs.get(1).contains("\"id\":\"20260301-100000\""), runs.get(1));

        s.store("harness-bench").setDetail("20261215-094542", true);
        assertFalse(s.record(run("harness-bench", "20261215-094542", "jllm", "m", List.of(), List.of("j2"),
                task("20261215-094542", "t1", "pass"))));
        StoredRun again = s.store("harness-bench").run("20261215-094542").orElseThrow();
        assertTrue(again.detail());
        assertEquals(List.of("j1", "j2"), again.jobs());
        assertEquals(1, s.store("harness-bench").tasks(again).size());
        assertEquals(1, Files.readAllLines(repo.resolve("eval/data/2026B.harness-bench.detail.jsonl")).size());
    }

    @Test
    void notesAreNumberedOnceAndNeverReused() throws IOException {
        StoreService s = service();
        s.record(run("swe-bench", "20261209-100000", "jllm", "m", List.of(), List.of(), task("20261209-100000", "a", "pass")));
        s.record(run("swe-bench", "20261210-100000", "jllm", "m", List.of(), List.of(), task("20261210-100000", "a", "fail")));
        assertEquals(1, s.setNote("swe-bench", "20261209-100000", "first\n\n- line").note().n());
        assertEquals(1, s.setNote("swe-bench", "20261209-100000", "first, edited").note().n());
        assertEquals(2, s.setNote("swe-bench", "20261210-100000", "second").note().n());
        assertTrue(read("eval/data/swe-bench/notes/2.md").endsWith("\n\nsecond\n"));
        assertTrue(read("eval/data/swe-bench/index.md").contains("| [2](notes/2.md) |"));
        assertTrue(read("eval/index.md").contains("| [1](data/swe-bench/notes/1.md) |"));
        assertNull(s.setNote("swe-bench", "20261210-100000", "  ").note());
        assertFalse(Files.exists(repo.resolve("eval/data/swe-bench/notes/2.md")));
        assertEquals(3, s.setNote("swe-bench", "20261210-100000", "third").note().n());
    }

    @Test
    void detailPagesAndTheTaskPage() throws IOException {
        StoreService s = service();
        s.record(run("harness-bench", "20261215-094542", "jllm", "m", List.of(), List.of(),
                task("20261215-094542", "254-bibtex", "fail"), task("20261215-094542", "300-ok", "pass")));
        s.record(run("harness-bench", "20261216-094542", "jllm", "m", List.of(), List.of(),
                task("20261216-094542", "254-bibtex", "fail"), task("20261216-094542", "300-ok", "error")));
        s.record(run("harness-bench", "20261217-094542", "opencode", "m", List.of(), List.of(),
                task("20261217-094542", "254-bibtex", "pass")));
        String tasks = read("eval/data/harness-bench/tasks.md");
        assertTrue(tasks.contains("| 254-bibtex | jllm | m | 2 | 2 | 2 | 100.0% | "), tasks);
        assertTrue(tasks.contains("| 254-bibtex | opencode | m | 1 | 1 | 0 | 0.0% | "), tasks);
        assertTrue(tasks.contains("| 300-ok | jllm | m | 1 | 1 | 0 | 0.0% | "), tasks); // the error is not scored

        assertFalse(Files.exists(repo.resolve("eval/data/harness-bench/runs")));
        s.setDetail("harness-bench", "20261215-094542", true);
        String page = read("eval/data/harness-bench/runs/20261215-094542.md");
        assertTrue(page.contains("| 254-bibtex | fail | completed | 3 | 0.0100 | 1 | 100 |"), page);
        assertTrue(read("eval/data/harness-bench/index.md").contains("[20261215-094542](runs/20261215-094542.md)"));
        s.setDetail("harness-bench", "20261215-094542", false);
        assertFalse(Files.exists(repo.resolve("eval/data/harness-bench/runs")));
    }

    @Test
    void casesWithTrialsCountEveryTrial() throws IOException {
        StoreService s = service();
        StoredTask c = new StoredTask("20261127-165451", "1.1-agent-loop/read/compaction", 1, "pass", "", null, null, null,
                null, null, null, null, 4, 3, null);
        s.record(run("jllm-eval", "20261127-165451", "jllm", "haiku", List.of(), List.of(), c));
        String tasks = read("eval/data/jllm-eval/tasks.md");
        assertTrue(tasks.contains("## By group"), tasks);
        assertTrue(tasks.contains("| 1.1-agent-loop | jllm | haiku | 1 | 4 | 1 | 25.0% | "), tasks);
    }

    @Test
    void deleteRemovesEverythingOfTheRunAndNothingShared() throws IOException {
        Path raw = Files.createDirectories(repo.resolve("eval/results/swe/20261214-203617-b01/trial-1"));
        Files.writeString(raw.resolve("x.json"), "{}");
        Path total = Files.writeString(repo.resolve("eval/results/swe/20261214-203617-total.md"), "t");
        Path jobs = Files.createDirectories(repo.resolve("eval/results/_runner"));
        for (String f : List.of("job-a.log", "job-a.json", "job-a.job.json", "job-b.log", "job-ab.log")) {
            Files.writeString(jobs.resolve(f), "x");
        }
        StoreService s = service();
        s.record(run("swe-bench", "20261214-203617", "jllm", "m",
                List.of("eval/results/swe/20261214-203617-b01", "eval/results/swe/20261214-203617-total.md", "eval/results/swe/gone"),
                List.of("job-a", "job-b"), task("20261214-203617", "a", "pass")));
        s.record(run("harness-bench", "20261215-100000", "jllm", "m", List.of(), List.of("job-b"), task("20261215-100000", "a", "pass")));
        s.setDetail("swe-bench", "20261214-203617", true);
        s.setNote("swe-bench", "20261214-203617", "n");

        StoreService.DeletePlan plan = s.deletePlan("swe-bench", "20261214-203617");
        assertEquals(List.of("eval/data/swe-bench/runs/20261214-203617.md", "eval/data/swe-bench/notes/1.md",
                "eval/results/swe/20261214-203617-b01", "eval/results/swe/20261214-203617-total.md",
                "eval/results/_runner/job-a.job.json", "eval/results/_runner/job-a.json", "eval/results/_runner/job-a.log"), plan.files());
        assertEquals(1, plan.taskLines());

        s.delete("swe-bench", "20261214-203617");
        assertTrue(s.store("swe-bench").read().runs().isEmpty());
        assertEquals(2, s.store("swe-bench").read().nextNote()); // the number stays used
        assertFalse(Files.exists(raw.getParent()));
        assertFalse(Files.exists(total));
        assertFalse(Files.exists(jobs.resolve("job-a.log")));
        assertTrue(Files.exists(jobs.resolve("job-b.log"))); // still a job of the harness-bench run
        assertTrue(Files.exists(jobs.resolve("job-ab.log")));
        assertFalse(Files.exists(repo.resolve("eval/data/2026B.swe-bench.detail.jsonl")));
        assertFalse(Files.exists(repo.resolve("eval/data/swe-bench/runs")));
        assertFalse(Files.exists(repo.resolve("eval/data/swe-bench/notes")));
        assertFalse(read("eval/index.md").contains("20261214-203617"));
    }

    @Test
    void rawPathsOutsideTheResultsFoldersAreRefused() {
        StoreService s = service();
        assertThrows(IllegalArgumentException.class, () -> s.rawPath("eval/data"));
        assertThrows(IllegalArgumentException.class, () -> s.rawPath("eval/results"));
        assertThrows(IllegalArgumentException.class, () -> s.rawPath("eval/results/../../pom.xml"));
        assertThrows(IllegalArgumentException.class, () -> s.rawPath("eval/results/_runner"));
        assertThrows(IllegalArgumentException.class, () -> s.rawPath("eval/results/_cache"));
        assertEquals(repo.resolve("eval/jllm-eval/eval-results/m/run-1").normalize(), s.rawPath("eval/jllm-eval/eval-results/m/run-1"));
    }

    @Test
    void rebuildReadsTheRawOutputAgainAndKeepsTheFlagAndNote() throws IOException {
        Path d = Files.createDirectories(repo.resolve("eval/results/harness-bench/20261215-094542"));
        ObjectNode report = JSON.createObjectNode();
        report.put("benchmark", "harness-bench").put("run_id", "20261215-094542").put("date", "2026-12-15T09:45:42")
                .put("model", "anthropic/m").put("commit", "812a7c2823ac0f76").put("label", "Passed");
        report.putArray("rows").addObject().put("task_id", "t").put("passed", true).put("outcome", "completed");
        ObjectNode root = JSON.createObjectNode();
        root.set("report", report);
        JSON.writeValue(d.resolve("run.json").toFile(), root);
        StoreService s = service();
        s.record(StoreImport.fromResults(repo, "harness-bench", "20261215-094542", List.of("j")).orElseThrow());
        s.setDetail("harness-bench", "20261215-094542", true);
        s.setNote("harness-bench", "20261215-094542", "kept");

        report.withArray("rows").addObject().put("task_id", "u").put("passed", false).put("outcome", "completed");
        JSON.writeValue(d.resolve("run.json").toFile(), root);
        StoredRun r = s.rebuild("harness-bench", "20261215-094542").orElseThrow();
        assertEquals(2, r.totals().tasks());
        assertTrue(r.detail());
        assertEquals("kept", r.note().text());
        assertEquals(List.of("20261215-094542"), s.rebuildAll("harness-bench").rebuilt());

        Files.delete(d.resolve("run.json"));
        Files.delete(d);
        assertTrue(s.rebuild("harness-bench", "20261215-094542").isEmpty());
        StoreService.Rebuilt again = s.rebuildAll("harness-bench");
        assertEquals(List.of("20261215-094542"), again.averaged());
        assertEquals(List.of(), again.skipped());
    }

    private void batch(String run, String model, String thinking, int tasks, int workers, String... ids) throws IOException {
        Path d = Files.createDirectories(repo.resolve("eval/results/harness-bench/" + run));
        ObjectNode report = JSON.createObjectNode();
        report.put("benchmark", "harness-bench").put("run_id", run).put("date", "2026-12-15T09:45:42").put("model", model)
                .put("harness", "jllm").put("commit", "812a7c2823ac0f76").put("label", "Passed").put("duration_s", 60);
        report.putObject("params").put("thinking", thinking).put("tasks", tasks).put("workers", workers);
        for (String id : ids) {
            report.withArray("rows").addObject().put("task_id", id).put("passed", true).put("outcome", "completed");
        }
        ObjectNode root = JSON.createObjectNode();
        root.set("report", report);
        JSON.writeValue(d.resolve("run.json").toFile(), root);
    }

    @Test
    void batchesThatDifferOnlyInTheirTasksAreOneRun() throws IOException {
        batch("20261215-094542-b01", "anthropic/m", "high", 2, 2, "a", "b");
        batch("20261215-094542-b02", "anthropic/m", "high", 1, 4, "c");
        StoredRun r = StoreImport.fromResults(repo, "harness-bench", "20261215-094542", List.of()).orElseThrow().run();
        assertEquals("final", r.status());
        assertEquals(3, r.params().get("tasks").asInt());
        assertEquals("2, 4", r.params().get("workers").asText());
        assertEquals(120L, r.totals().durationS());
    }

    @Test
    void batchesWithAnotherModelOrSettingAreInconsistent() throws IOException {
        batch("20261215-094542-b01", "anthropic/m", "high", 1, 2, "a");
        batch("20261215-094542-b02", "anthropic/n", "low", 1, 2, "b");
        StoredRun r = StoreImport.fromResults(repo, "harness-bench", "20261215-094542", List.of()).orElseThrow().run();
        assertEquals("inconsistent (20261215-094542-b02: model anthropic/n (first anthropic/m), thinking \"low\" (first \"high\"))", r.status());
        assertFalse(r.isFinal());
    }

    @Test
    void averagesLeaveOutTasksThatNeverRanAndWallClockHasNoFallback() {
        List<StoredTask> lines = List.of(
                new StoredTask("r", "a", 1, StoredTask.PASS, "completed", 3, null, 10_000L, 100L, 50L, 0L, 0L, null, null, null),
                new StoredTask("r", "b", 1, StoredTask.FAIL, "max_turns", 9, null, 30_000L, 300L, 150L, 0L, 0L, null, null, null),
                new StoredTask("r", "c", 1, StoredTask.ERROR, "infrastructure_error", 0, null, 0L, 0L, 0L, 0L, 0L, null, null, null));
        RunTotals t = RunTotals.of(lines, null);
        assertEquals(20.0, t.avgTaskS());
        assertEquals(300L, t.tokensPerTask());
        assertNull(t.durationS());
        assertEquals(3600L, RunTotals.of(lines, 3600L).durationS());

        RunTotals stored = StoreJson.run(StoreJson.run(new StoredRun("20261215-094542", "", "jllm", "m", List.of(), "final", "Passed",
                null, t, List.of(), List.of(), false, null))).totals();
        assertEquals(t, stored);

        RunTotals old = new RunTotals(3, 1, 1, 0, null, 600L, null, null, null, null, null, 99L, null, null);
        RunTotals averaged = old.withAverages(lines);
        assertEquals(20.0, averaged.avgTaskS());
        assertEquals(300L, averaged.tokensPerTask());
        assertEquals(99L, averaged.durationS());
        assertEquals(200L, old.withAverages(List.of()).tokensPerTask());
    }

    @Test
    void harnessBenchTaskKeepsCallsAndTheHarnessFigures() {
        TaskRow row = new TaskRow("t", true, "completed", 4, 0.1, 1000, List.of(), null, 1, 0, null, null, 10, 20, 30, 40, 5,
                "reported", 4, 3, new TaskRow.HarnessUsage(11, 15, 5, 29, 41), "lev1");
        StoredTask t = StoreImport.task("r", row, true);
        assertEquals(4, t.extra().get("calls").asLong());
        assertEquals(3, t.extra().get("calls_with_usage").asLong());
        JsonNode own = t.extra().get("harness_usage");
        assertEquals(11, own.get("input").asLong());
        assertEquals(15, own.get("output").asLong());
        assertEquals(5, own.get("thinking").asLong());
        assertEquals(29, own.get("cache_read").asLong());
        assertEquals(41, own.get("cache_write").asLong());
        assertEquals(row, RunReport.parse(ReportJson.of(new RunInfo("harness-bench", "r", "", "m", "jllm", "", null, "Passed", 0,
                false, false, null), List.of(row))).rows().get(0));
        assertEquals(List.of("- Model calls with usage data: 3/4 (75.0%)",
                        "- Harness's own figures: input 11, output 15, thinking 5, cache read 29, cache write 41"
                                + " (as the harness reports them: its output may leave thinking out)"),
                StorePages.measuredLines(List.of(t)));
    }

    @Test
    void jllmEvalSummaryCasesBecomeTaskLines() {
        ObjectNode summary = JSON.createObjectNode();
        summary.putObject("run").put("runFolder", "run-20261127-165451").put("model", "claude-haiku-5-5")
                .put("startTime", "2026-11-27T16:54:51Z").put("endTime", "2026-11-27T16:59:21Z")
                .put("commit", "716954c6b6e149f0").put("target", "anthropic:anthropic");
        summary.putObject("overall").putObject("tokens").put("input", 1).put("output", 2).put("cacheRead", 3).put("cacheWrite", 4);
        summary.putArray("cases").addObject().put("key", "1.1-agent-loop/a/compaction").put("passed", true).put("trials", 2).put("passes", 2);
        summary.withArray("cases").addObject().put("key", "1.1-agent-loop/b/compaction").put("passed", false).put("trials", 1).put("passes", 0)
                .put("flaky", true);
        StoreImport.Imported i = StoreImport.fromJllmEvalSummary(summary, List.of(), List.of());
        assertEquals("jllm-eval", i.eval());
        assertEquals("20261127-165451", i.run().id());
        assertEquals("2026-11-27T16:54:51", i.run().date());
        assertEquals(List.of("716954c6b6e1"), i.run().commits());
        assertEquals(270L, i.run().totals().durationS());
        assertEquals(10L, i.run().totals().tokens());
        assertEquals(2, i.run().totals().tasks());
        assertEquals(1, i.run().totals().passed());
        assertEquals(2, i.tasks().get(0).scoredTrials());
        assertTrue(i.tasks().get(1).extra().path("flaky").asBoolean());
    }
}
