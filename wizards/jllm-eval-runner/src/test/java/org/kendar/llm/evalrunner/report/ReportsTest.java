package org.kendar.llm.evalrunner.report;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.evalrunner.store.EvalStore;
import org.kendar.llm.evalrunner.store.StoredRun;
import org.kendar.llm.evalrunner.store.StoredTask;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReportsTest {
    @TempDir
    Path tmp;

    private Path results() {
        return tmp.resolve("eval").resolve("results");
    }

    private EvalStore store(String eval) {
        return new EvalStore(tmp.resolve("eval/data"), eval);
    }

    private static List<String> mainRows(Path index) throws IOException {
        return Fixtures.read(index).lines().filter(l -> l.startsWith("| 2")).toList();
    }

    private Path single(String id, String date, int rows) throws IOException {
        var all = List.of(Fixtures.row("b", true, "completed"), Fixtures.row("a", false, "completed"));
        return Fixtures.run(results(), Fixtures.report("swe", id, date, all.subList(0, rows).toArray(new ObjectNode[0])));
    }

    @Test
    void finalSingleRunsAreRecordedInTheStoreAndReplaced() throws IOException {
        Reports r = new Reports(results());
        r.renderSummary(single("20261120-100000", "2026-11-20T10:00:00", 2), "job-1");
        r.renderSummary(single("20261122-100000", "2026-11-22T10:00:00", 1), "job-2");
        r.renderSummary(single("20261120-100000", "2026-11-20T10:00:00", 1), "job-3");
        List<StoredRun> runs = store("swe-bench").read().runs();
        assertEquals(List.of("20261120-100000", "20261122-100000"), runs.stream().map(StoredRun::id).toList());
        StoredRun first = runs.get(0);
        assertEquals(1, first.totals().tasks());
        assertEquals(List.of("job-1", "job-3"), first.jobs());
        assertEquals(List.of("eval/results/swe/20261120-100000"), first.raw());
        assertEquals(1, store("swe-bench").tasks(first).size());
        List<String> main = mainRows(tmp.resolve("eval/index.md"));
        assertEquals(2, main.size());
        assertTrue(main.get(0).startsWith("| 2026-11-22 | swe-bench | 20261122-100000 | jllm | anthropic/claude-sonnet-5-5 |  | final | 1/1 |"), main.get(0));
        assertTrue(Files.isRegularFile(tmp.resolve("eval/data/swe-bench/index.md")));
        assertTrue(Files.isRegularFile(tmp.resolve("eval/data/swe-bench/tasks.md")));
    }

    @Test
    void fakeAndBatchRunsAreNotRecorded() throws IOException {
        var rep = Fixtures.report("swe", "20261120-090000", "2026-11-20T10:00:00", Fixtures.row("a", true, "completed"));
        rep.put("fake", true);
        Reports r = new Reports(results());
        r.renderSummary(Fixtures.run(results(), rep), null);
        r.renderSummary(Fixtures.run(results(), Fixtures.report("swe", "20261120-100000-b01", "2026-11-20T10:00:00",
                Fixtures.row("a", true, "completed"))), null);
        assertTrue(Files.isRegularFile(results().resolve("swe/20261120-090000/summary.md")));
        assertTrue(Files.isRegularFile(results().resolve("swe/20261120-100000-b01/summary.md")));
        assertFalse(Files.exists(tmp.resolve("eval/data")));
        assertFalse(Files.exists(tmp.resolve("eval/index.md")));
    }

    @Test
    void incompleteAndPatchRunsAreNotRecorded() throws IOException {
        var inc = Fixtures.report("swe", "20261120-100000", "2026-11-20T10:00:00", Fixtures.row("a", true, "completed"));
        inc.put("unfinished", 2);
        var patch = Fixtures.report("swe", "20261121-100000", "2026-11-21T10:00:00", Fixtures.row("a", true, "completed"));
        patch.put("label", "Patch");
        Reports r = new Reports(results());
        r.renderSummary(Fixtures.run(results(), inc), null);
        r.renderSummary(Fixtures.run(results(), patch), null);
        assertEquals(List.of(), store("swe-bench").read().runs());
        patch.put("label", "Resolved");
        r.renderSummary(Fixtures.run(results(), patch), null);
        r.renderSummary(Fixtures.run(results(), patch), null);
        List<StoredRun> runs = store("swe-bench").read().runs();
        assertEquals(1, runs.size());
        assertEquals("Resolved", runs.get(0).label());
    }

    @Test
    void batchesAreOneRunRecordedThenReplaced() throws IOException {
        Reports r = new Reports(results());
        Fixtures.run(results(), Fixtures.report("swe", "20261120-100000-b01", "2026-11-20T10:00:00",
                Fixtures.row("a", true, "completed"), Fixtures.row("b", false, "completed")));
        Fixtures.run(results(), Fixtures.report("swe", "20261120-100000-b02", "2026-11-20T11:00:00",
                Fixtures.row("c", null, "setup_error")));
        assertEquals(Reports.Recorded.RECORDED, r.record("swe", "20261120-100000", "job-1"));
        assertEquals(Reports.Recorded.ALREADY, r.record("swe", "20261120-100000", null));
        assertEquals(Reports.Recorded.NOTHING, r.record("swe", "20990101-000000", null));
        StoredRun run = store("swe-bench").run("20261120-100000").orElseThrow();
        assertEquals("2026-11-20T10:00:00", run.date());
        assertEquals("jllm", run.harness());
        assertEquals(List.of("abc123def456"), run.commits());
        assertEquals(3, run.totals().tasks());
        assertEquals(1, run.totals().passed());
        assertEquals(1, run.totals().errors());
        assertEquals(List.of("eval/results/swe/20261120-100000-b01", "eval/results/swe/20261120-100000-b02"), run.raw());
        assertEquals(List.of("job-1"), run.jobs());
        List<StoredTask> tasks = store("swe-bench").tasks(run);
        assertEquals(List.of("pass", "fail", "error"), tasks.stream().map(StoredTask::result).toList());
        assertTrue(r.findRuns().stream().anyMatch(e -> e.stamp().equals("20261120-100000") && e.recorded()));
    }

    @Test
    void miniBatchFoldersAreOneRun() throws IOException {
        Path b = Files.createDirectories(results().resolve("mini/20261121-090000/batch-01"));
        Files.writeString(b.resolve("score.json"), """
                {"agent": "mini-SWE-agent", "run_id": "20261121-090000-batch-01", "model": "m", "dataset": "d", "split": "test",
                 "instances": ["x__1", "y__2"], "resolved": ["y__2"]}""");
        Files.createDirectories(b.resolveSibling("batch-02"));
        Reports r = new Reports(results());
        assertEquals(Reports.Recorded.RECORDED, r.record("mini", "20261121-090000", null));
        StoredRun run = store("swe-bench").run("20261121-090000").orElseThrow();
        assertEquals("mini-swe-agent", run.harness());
        assertEquals("Resolved", run.label());
        assertEquals("incomplete (1/2 batches)", run.status());
        assertEquals("2026-11-21T09:00:00", run.date());
        assertEquals(2, run.totals().tasks());
        assertEquals(1, run.totals().passed());
        assertEquals(List.of("eval/results/mini/20261121-090000"), run.raw());
    }

    private Path fixture() throws IOException {
        Path res = results();
        Fixtures.summaryBatch(res, "swe", "20261214-203617-b01", 1, 3, "final", "Resolved");
        Fixtures.summaryBatch(res, "swe", "20261214-203617-b02", 2, 3, "final", "Resolved");
        Fixtures.summaryBatch(res, "swe", "20261215-100000-b01", 1, 3, "final", "Resolved");
        Files.createDirectories(res.resolve("swe/20261215-100000-b02")); // running: no summary yet
        Fixtures.summaryBatch(res, "harness-bench", "20261216-080000-b01", 2, 2, "final", "Passed");
        Path plan = Files.createDirectories(res.resolve("harness-bench/20261216-080000"));
        Files.writeString(plan.resolve("run.json"), "{\"batches\": [{\"run\": \"20261216-080000-b01\", \"units\": []}, {\"run\": \"20261216-080000-b02\", \"units\": []}]}");
        Fixtures.summaryBatch(res, "harness-bench", "20261215-092617", 0, 1, "fake (not a benchmark result)", "Passed");
        Files.createDirectories(res.resolve("_cache"));
        return res;
    }

    @Test
    void findRuns() throws IOException {
        Map<String, RunEntry> got = new Reports(fixture()).findRuns().stream()
                .collect(Collectors.toMap(e -> e.bench() + " " + e.stamp(), Function.identity()));
        assertEquals(4, got.size());
        assertEquals(new RunEntry("swe", "jllm", "20261214-203617", true, 2, null, 2, true, true, false, null), got.get("swe 20261214-203617"));
        assertEquals(new RunEntry("swe", "jllm", "20261215-100000", true, 2, null, 1, false, false, false, null), got.get("swe 20261215-100000"));
        assertEquals(new RunEntry("harness-bench", "harness-bench", "20261216-080000", true, 1, 2, 1, false, false, false, "base"),
                got.get("harness-bench 20261216-080000"));
        assertEquals(new RunEntry("harness-bench", "harness-bench", "20261215-092617", false, 0, null, 1, true, false, false, "base"),
                got.get("harness-bench 20261215-092617"));
    }

    @Test
    void onlyAnUnfinishedRunIsDeleted() throws IOException {
        Path res = fixture();
        Files.writeString(res.resolve("swe/20261215-100000-total.md"), "# total\n");
        Files.writeString(res.resolve("swe/20261215-100000-b02/partial.txt"), "x");
        Reports r = new Reports(res);
        List<String> files = List.of("eval/results/swe/20261215-100000-b01", "eval/results/swe/20261215-100000-b02",
                "eval/results/swe/20261215-100000-total.md");
        assertEquals(files, r.unfinishedFiles("swe", "20261215-100000"));
        assertEquals(files, r.deleteUnfinished("swe", "20261215-100000"));
        assertFalse(Files.exists(res.resolve("swe/20261215-100000-b01")));
        assertFalse(Files.exists(res.resolve("swe/20261215-100000-total.md")));
        assertTrue(Files.isDirectory(res.resolve("swe/20261214-203617-b01")), "other runs stay");
        assertTrue(r.findRuns().stream().noneMatch(e -> e.stamp().equals("20261215-100000")));

        // a harness-bench run: its batches and its plan folder
        assertEquals(List.of("eval/results/harness-bench/20261216-080000", "eval/results/harness-bench/20261216-080000-b01"),
                r.deleteUnfinished("harness-bench", "20261216-080000"));

        assertThrows(IllegalStateException.class, () -> r.unfinishedFiles("swe", "20261214-203617"), "final run kept");
        assertThrows(IllegalArgumentException.class, () -> r.unfinishedFiles("swe", "20990101-000000"));
        assertThrows(IllegalArgumentException.class, () -> r.unfinishedFiles("..", "20261214-203617"));
        assertThrows(IllegalArgumentException.class, () -> r.unfinishedFiles("swe", "../x"));
    }

    @Test
    void sweTotalWithFindings() throws IOException {
        Path res = fixture();
        Path inst = Files.createDirectories(res.resolve("swe/20261214-203617-b02/trial-1/instances/django__x"));
        Files.writeString(inst.resolve("jllm-result.json"), "{\"outcome\":\"max_turns\",\"toolCalls\":[{\"name\":\"bash\",\"isError\":true},{\"name\":\"bash\",\"isError\":true},{\"name\":\"edit\",\"isError\":false}]}");
        Files.writeString(inst.resolve("cli-output.txt"), "WARN: a\n  ERROR b \nWARN: a\nWARNx c\n");
        Files.createDirectories(res.resolve("swe/20261214-203617-b02/trial-1/instances/django__y"));
        RunTotal.Written w = new Reports(res).writeTotal("swe", "20261214-203617", null);
        assertTrue(w.complete());
        assertEquals("""
                # Total of all batches

                - TOTAL resolved: 3/6 (50.0%)

                | Batch | Resolved |
                |---|---|
                | 20261214-203617-b01 | 1/3 |
                | 20261214-203617-b02 | 2/3 |

                ## Errors and warnings

                - 20261214-203617-b02 django__x: outcome max_turns
                - 20261214-203617-b02 django__x: 2 failed tool call(s) (bash)
                - 20261214-203617-b02 django__y: no jllm-result.json
                - 2x WARN a
                - 1x ERROR b
                """, Fixtures.read(res.resolve("swe/20261214-203617-total.md")));
        RunTotal.Written running = new Reports(res).writeTotal("swe", "20261215-100000", null);
        assertFalse(running.complete());
        assertTrue(Fixtures.read(running.file()).contains("- No result (rerun or resume): 20261215-100000-b02\n"));
        assertTrue(Fixtures.read(running.file()).contains("- Errors: none\n- Warnings: none\n"));
    }

    @Test
    void harnessBenchTotalAndFinishRun() throws IOException {
        Path res = results();
        Path plan = Files.createDirectories(res.resolve("harness-bench/20261216-080000"));
        Files.writeString(plan.resolve("run.json"), "{\"batches\": [{\"run\": \"20261216-080000-b01\"}, {\"run\": \"20261216-080000-b02\"}]}");
        var a = Fixtures.row("a", true, "completed");
        a.put("cost_usd", 0.1);
        Fixtures.run(res, Fixtures.report("harness-bench", "20261216-080000-b01", "2026-12-16T08:00:00", a));
        Reports r = new Reports(res);
        assertEquals(Reports.Recorded.NOTHING, r.finishRun("harness-bench", "20261216-080000", "job-1")); // b02 is missing
        assertFalse(Files.exists(tmp.resolve("eval/data")));
        Fixtures.run(res, Fixtures.report("harness-bench", "20261216-080000-b02", "2026-12-16T09:00:00", Fixtures.row("b", false, "completed")));
        assertEquals(Reports.Recorded.RECORDED, r.finishRun("harness-bench", "20261216-080000", "job-2"));
        String total = Fixtures.read(res.resolve("harness-bench/20261216-080000-total.md"));
        assertTrue(total.startsWith("""
                # harness-bench run 20261216-080000: all batches

                - Batches: 2
                - Status: final
                - Passed: 1/2
                - Cost: 0.1000 USD
                - Model: anthropic/claude-sonnet-5-5
                - Harness: jllm
                - Thinking level: unknown
                """), total);
        assertTrue(total.contains("\nPer batch: [20261216-080000-b01](20261216-080000-b01/summary.md), [20261216-080000-b02](20261216-080000-b02/summary.md)\n"), total);
        assertTrue(total.contains("## Statistics\n\n### All tasks\n"), total);
        StoredRun run = store("harness-bench").run("20261216-080000").orElseThrow();
        assertEquals(List.of("eval/results/harness-bench/20261216-080000-b01", "eval/results/harness-bench/20261216-080000-b02",
                "eval/results/harness-bench/20261216-080000", "eval/results/harness-bench/20261216-080000-total.md"), run.raw());
        assertEquals(0.1, run.totals().costUsd(), 1e-9);
        assertEquals(0L, run.totals().thinking());
    }

    @Test
    void batchesWithAnotherModelMakeAnInconsistentTotalStillRecorded() throws IOException {
        Path res = results();
        Path plan = Files.createDirectories(res.resolve("harness-bench/20261216-080000"));
        Files.writeString(plan.resolve("run.json"), "{\"batches\": [{\"run\": \"20261216-080000-b01\"}, {\"run\": \"20261216-080000-b02\"}]}");
        Fixtures.run(res, Fixtures.report("harness-bench", "20261216-080000-b01", "2026-12-16T08:00:00", Fixtures.row("a", true, "completed")));
        ObjectNode other = Fixtures.report("harness-bench", "20261216-080000-b02", "2026-12-16T09:00:00", Fixtures.row("b", false, "completed"));
        other.put("model", "anthropic/claude-haiku-5-5");
        Fixtures.run(res, other);
        Reports r = new Reports(res);
        assertEquals(Reports.Recorded.RECORDED, r.finishRun("harness-bench", "20261216-080000", "job-1"));
        String total = Fixtures.read(res.resolve("harness-bench/20261216-080000-total.md"));
        assertTrue(total.contains("\n- Status: inconsistent (models anthropic/claude-sonnet-5-5, anthropic/claude-haiku-5-5)\n"), total);
        StoredRun run = store("harness-bench").run("20261216-080000").orElseThrow();
        assertTrue(run.status().startsWith("inconsistent (20261216-080000-b02: model "), run.status());
    }

    @Test
    void renderSummariesOnlyRendersStaleRuns() throws IOException {
        Path d = Fixtures.run(results(), Fixtures.report("swe", "20261120-100000-b01", "2026-11-20T10:00:00", Fixtures.row("a", true, "completed")));
        Fixtures.summaryBatch(results(), "swe", "old", 1, 1, "final", "Resolved"); // no report: never rewritten
        Reports r = new Reports(results());
        assertEquals(List.of(d.resolve("summary.md")), r.renderSummaries(results(), null));
        assertEquals(List.of(), r.renderSummaries(results(), null));
        Files.setLastModifiedTime(d.resolve("run.json"), FileTime.fromMillis(System.currentTimeMillis() + 60_000));
        assertEquals(List.of(d.resolve("summary.md")), r.renderSummaries(results().resolve("swe"), null));
        assertEquals(List.of(), r.renderSummaries(results().resolve("nothing-here"), null));
    }

    @Test
    void aggregateWithoutScoredBatchIsNull() throws IOException {
        Files.createDirectories(results().resolve("swe/20261120-100000-b01"));
        Files.writeString(results().resolve("swe/20261120-100000-b01/summary.md"), "# running\n");
        assertNull(BenchIndex.aggregateBatches(results().resolve("swe"), "20261120-100000"));
    }
}
