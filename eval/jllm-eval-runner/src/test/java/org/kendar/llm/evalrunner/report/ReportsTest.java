package org.kendar.llm.evalrunner.report;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReportsTest {
    @TempDir
    Path tmp;

    private Path results() {
        return tmp.resolve("eval").resolve("results");
    }

    private static List<String> dataRows(Path index) throws IOException {
        return Fixtures.read(index).lines().filter(l -> l.contains("](")).toList();
    }

    private static List<String> mainRows(Path index) throws IOException {
        return Fixtures.read(index).lines().filter(l -> l.startsWith("| 2")).toList();
    }

    private Path single(String id, String date, int rows) throws IOException {
        var all = List.of(Fixtures.row("b", true, "completed"), Fixtures.row("a", false, "completed"));
        return Fixtures.run(results(), Fixtures.report("swe", id, date, all.subList(0, rows).toArray(new com.fasterxml.jackson.databind.node.ObjectNode[0])));
    }

    @Test
    void singleRunsUpsertTheIndexNewestFirst() throws IOException {
        Reports r = new Reports(results());
        r.renderSummary(single("r1", "2026-11-20T10:00:00", 2));
        r.renderSummary(single("r2", "2026-11-22T10:00:00", 1));
        r.renderSummary(single("r1", "2026-11-20T10:00:00", 1));
        List<String> data = dataRows(results().resolve("swe/index.md"));
        assertEquals(2, data.size());
        assertTrue(data.get(0).contains("[r2](r2/summary.md)"));
        assertTrue(data.get(1).contains("| 1/1 |"));
        assertTrue(Fixtures.read(results().resolve("swe/index.md")).startsWith("# swe runs\n\n" + BenchIndex.INDEX_HEADER));
        assertEquals(2, mainRows(tmp.resolve("eval/index.md")).size());
        // final single runs are appended once
        assertEquals(2, Files.readAllLines(tmp.resolve("eval/results.json")).size());
    }

    @Test
    void fakeAndBatchRunsWriteNoIndex() throws IOException {
        var rep = Fixtures.report("swe", "f", "2026-11-20T10:00:00", Fixtures.row("a", true, "completed"));
        rep.put("fake", true);
        Reports r = new Reports(results());
        r.renderSummary(Fixtures.run(results(), rep));
        r.renderSummary(Fixtures.run(results(), Fixtures.report("swe", "20261120-100000-b01", "2026-11-20T10:00:00",
                Fixtures.row("a", true, "completed"))));
        assertTrue(Files.isRegularFile(results().resolve("swe/f/summary.md")));
        assertTrue(Files.isRegularFile(results().resolve("swe/20261120-100000-b01/summary.md")));
        assertFalse(Files.exists(results().resolve("swe/index.md")));
        assertFalse(Files.exists(tmp.resolve("eval/results.json")));
    }

    @Test
    void incompleteAndPatchRunsAreIndexedButNotRecorded() throws IOException {
        var inc = Fixtures.report("swe", "inc", "2026-11-20T10:00:00", Fixtures.row("a", true, "completed"));
        inc.put("unfinished", 2);
        var patch = Fixtures.report("swe", "patch", "2026-11-21T10:00:00", Fixtures.row("a", true, "completed"));
        patch.put("label", "Patch");
        Reports r = new Reports(results());
        r.renderSummary(Fixtures.run(results(), inc));
        r.renderSummary(Fixtures.run(results(), patch));
        assertEquals(2, dataRows(results().resolve("swe/index.md")).size());
        assertFalse(Files.exists(tmp.resolve("eval/results.json")));
        patch.put("label", "Resolved");
        r.renderSummary(Fixtures.run(results(), patch));
        r.renderSummary(Fixtures.run(results(), patch));
        List<String> lines = Files.readAllLines(tmp.resolve("eval/results.json"));
        assertEquals(1, lines.size());
        assertTrue(lines.get(0).contains("\"run\":\"patch\""));
    }

    @Test
    void batchesCollapseIntoOneRowAndAreRecordedOnce() throws IOException {
        Reports r = new Reports(results());
        Fixtures.run(results(), Fixtures.report("swe", "20261120-100000-b01", "2026-11-20T10:00:00",
                Fixtures.row("a", true, "completed"), Fixtures.row("b", false, "completed")));
        Fixtures.run(results(), Fixtures.report("swe", "20261120-100000-b02", "2026-11-20T11:00:00",
                Fixtures.row("c", false, "completed")));
        r.renderSummary(single("other", "2026-11-19T10:00:00", 1));
        assertEquals(Reports.Recorded.RECORDED, r.record("swe", "20261120-100000"));
        assertEquals(Reports.Recorded.ALREADY, r.record("swe", "20261120-100000"));
        assertEquals(Reports.Recorded.NOTHING, r.record("swe", "20990101-000000"));
        List<String> data = dataRows(results().resolve("swe/index.md"));
        assertEquals(2, data.size());
        assertTrue(data.get(0).contains("[20261120-100000](20261120-100000-b01/summary.md) (2 batches)") && data.get(0).contains("| 1/3 |"), data.get(0));
        assertTrue(data.get(1).contains("[other](other/summary.md)"));
        List<String> lines = Files.readAllLines(tmp.resolve("eval/results.json"));
        assertEquals(2, lines.size()); // other, then the batched run
        JsonNode rec = Fixtures.JSON.readTree(lines.get(1));
        assertEquals("20261120-100000", rec.get("run").asText());
        assertEquals("jllm", rec.get("harness").asText());
        assertEquals(3, rec.get("total").asInt());
        assertEquals(0.3333, rec.get("pass_rate").asDouble());
        assertEquals(List.of("abc123def456"), List.of(rec.get("commits").get(0).asText()));
    }

    @Test
    void legacyBatchRowsAndOldIndexesAreRewritten() throws IOException {
        Fixtures.summaryBatch(results(), "swe", "20261214-203617-b01", 1, 3, "final", "Resolved");
        Fixtures.summaryBatch(results(), "swe", "20261214-203617-b02", 2, 3, "final", "Resolved");
        Files.writeString(results().resolve("swe/index.md"), "# swe runs\n\n| Date | Run |\n|---|---|\n"
                + "| 2026-12-14 | [20261214-203617-b01](20261214-203617-b01/summary.md) | m | final | 1/3 | 33.3% | 0.00 | 0.0000 | x |\n"
                + "| 2026-12-01 | [old](old/summary.md) | m | final | 1/3 | 33.3% | 0.00 | 0.0000 | abc |\n");
        BenchIndex.finishBatches(results().resolve("swe"), "swe", "other");
        List<String> data = dataRows(results().resolve("swe/index.md"));
        assertEquals(List.of(
                "| 2026-12-14 | [20261214-203617](20261214-203617-b01/summary.md) (2 batches) | llamacpp/Qwen4-35B-A3B | jllm | final | 3/6 | 50.0% | 1.00 | 0.1667 | 6.0k | 1.0k | - | - | b0b25fc899d4 |",
                "| 2026-12-01 | [old](old/summary.md) | m | - | final | 1/3 | 33.3% | 0.00 | 0.0000 | - | - | - | - | abc |"), data);
    }

    @Test
    void mainIndexCollapsesHarnessesAndKeepsNotesAndHandRows() throws IOException {
        Reports r = new Reports(results());
        Fixtures.run(results(), Fixtures.report("swe", "20261120-100000-b01", "2026-11-20T10:00:00", Fixtures.row("a", true, "completed")));
        r.record("swe", "20261120-100000");
        for (String bench : List.of("mini", "opencode")) {
            Path b = results().resolve(bench).resolve("20261121-090000").resolve("batch-01");
            Files.createDirectories(b);
            Files.writeString(b.resolve("summary.md"), "# x\n\n- Model: m\n- Resolved: 3/5 (60.0%)\n- Tokens: 5000 total, 1000 per instance ({})\n");
            Files.createDirectories(b.resolveSibling("batch-02"));
        }
        Path out = tmp.resolve("eval/index.md");
        Files.writeString(out, Fixtures.read(out) + "| 2026-01-01 | hand | [x](y) | m | final | 1/1 | 100.0% | - | - | - | - | - |\n\n## Notes\n\n- kept\n");
        r.writeMainIndex();
        List<String> data = mainRows(out);
        assertEquals(4, data.size(), String.join("\n", data));
        assertEquals("| 2026-11-21 | opencode | [20261121-090000](results/opencode/20261121-090000/batch-01/summary.md) (1 batches) | m | opencode | incomplete (1/2 batches) | 3/5 | 60.0% | - | - | 5.0k | 1.0k | - |", data.get(0));
        assertTrue(data.get(1).startsWith("| 2026-11-21 | mini | [20261121-090000](results/mini/"));
        assertTrue(data.get(2).startsWith("| 2026-11-20 | swe | [20261120-100000](results/swe/20261120-100000-b01/summary.md) (1 batches) |"));
        assertTrue(data.get(3).contains("| hand |"));
        assertTrue(Fixtures.read(out).endsWith("\n## Notes\n\n- kept\n"));
        assertEquals(Reports.Recorded.RECORDED, r.record("opencode", "20261121-090000"));
        assertTrue(Files.readAllLines(tmp.resolve("eval/results.json")).get(1).startsWith(
                "{\"date\":\"2026-11-21\",\"bench\":\"opencode\",\"harness\":\"opencode\",\"run\":\"20261121-090000\",\"model\":\"m\",\"status\":\"incomplete (1/2 batches)\",\"passed\":3,\"total\":5,\"pass_rate\":0.6,\"cost_usd\":null,\"cost_per_task\":null,\"tokens\":5000,\"tokens_per_task\":1000,\"thinking_tokens\":null,\"duration_s\":null,\"duration_s_per_task\":null,\"commits\":[]}"));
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
        assertEquals(new RunEntry("swe", "jllm", "20261214-203617", true, 2, null, 2, true, true, false), got.get("swe 20261214-203617"));
        assertEquals(new RunEntry("swe", "jllm", "20261215-100000", true, 2, null, 1, false, false, false), got.get("swe 20261215-100000"));
        assertEquals(new RunEntry("harness-bench", "harness-bench", "20261216-080000", true, 1, 2, 1, false, false, false),
                got.get("harness-bench 20261216-080000"));
        assertEquals(new RunEntry("harness-bench", "harness-bench", "20261215-092617", false, 0, null, 1, true, false, false),
                got.get("harness-bench 20261215-092617"));
    }

    @Test
    void rebuildIndexOnlyFinalBatchedRuns() throws IOException {
        Path res = fixture();
        List<Path> written = new Reports(res).rebuildIndex();
        assertEquals(List.of(res.resolve("swe/index.md"), tmp.resolve("eval/index.md")), written);
        List<String> rows = dataRows(res.resolve("swe/index.md"));
        assertEquals(1, rows.size());
        assertTrue(rows.get(0).contains("[20261214-203617](20261214-203617-b01/summary.md) (2 batches)") && rows.get(0).contains("| 3/6 |"));
        assertFalse(Files.exists(res.resolve("harness-bench/index.md")));
        List<String> main = mainRows(tmp.resolve("eval/index.md"));
        assertEquals(1, main.size());
        assertTrue(main.get(0).contains("| swe | [20261214-203617](results/swe/"));
        assertFalse(Files.exists(tmp.resolve("eval/results.json")));
    }

    @Test
    void recordIsIdempotentAndMarksTheRun() throws IOException {
        Reports r = new Reports(fixture());
        assertEquals(Reports.Recorded.RECORDED, r.record("swe", "20261214-203617"));
        assertEquals(Reports.Recorded.ALREADY, r.record("swe", "20261214-203617"));
        List<String> lines = Files.readAllLines(tmp.resolve("eval/results.json"));
        assertEquals(1, lines.size());
        assertEquals(3, Fixtures.JSON.readTree(lines.get(0)).get("passed").asInt());
        assertTrue(r.findRuns().stream().anyMatch(e -> e.stamp().equals("20261214-203617") && e.recorded()));
    }

    @Test
    void sweTotalWithFindings() throws IOException {
        Path res = fixture();
        Path inst = Files.createDirectories(res.resolve("swe/20261214-203617-b02/trial-1/instances/django__x"));
        Files.writeString(inst.resolve("jllm-result.json"), "{\"outcome\":\"max_turns\",\"toolCalls\":[{\"name\":\"bash\",\"isError\":true},{\"name\":\"bash\",\"isError\":true},{\"name\":\"edit\",\"isError\":false}]}");
        Files.writeString(inst.resolve("cli-output.txt"), "WARN: a\n  ERROR b \nWARN: a\nWARNx c\n");
        Files.createDirectories(res.resolve("swe/20261214-203617-b02/trial-1/instances/django__y"));
        RunTotal.Written w = new Reports(res).writeTotal("swe", "20261214-203617");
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
        RunTotal.Written running = new Reports(res).writeTotal("swe", "20261215-100000");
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
        assertEquals(Reports.Recorded.NOTHING, r.finishRun("harness-bench", "20261216-080000")); // b02 is missing
        Fixtures.run(res, Fixtures.report("harness-bench", "20261216-080000-b02", "2026-12-16T09:00:00", Fixtures.row("b", false, "completed")));
        assertEquals(Reports.Recorded.RECORDED, r.finishRun("harness-bench", "20261216-080000"));
        String total = Fixtures.read(res.resolve("harness-bench/20261216-080000-total.md"));
        assertTrue(total.startsWith("""
                # harness-bench run 20261216-080000: all batches

                - Batches: 2
                - Status: final
                - Passed: 1/2
                - Cost: 0.1000 USD
                - Model: anthropic/claude-sonnet-5-5
                - Harness: jllm
                """), total);
        assertTrue(total.contains("\nPer batch: [20261216-080000-b01](20261216-080000-b01/summary.md), [20261216-080000-b02](20261216-080000-b02/summary.md)\n"), total);
        assertTrue(total.contains("## Statistics\n\n### All tasks\n"), total);
        assertTrue(dataRows(res.resolve("harness-bench/index.md")).get(0)
                .contains("[20261216-080000](20261216-080000-total.md) (2 batches)"));
    }

    @Test
    void renderSummariesOnlyRendersStaleRuns() throws IOException {
        Path d = Fixtures.run(results(), Fixtures.report("swe", "20261120-100000-b01", "2026-11-20T10:00:00", Fixtures.row("a", true, "completed")));
        Fixtures.summaryBatch(results(), "swe", "old", 1, 1, "final", "Resolved"); // no report: never rewritten
        Reports r = new Reports(results());
        assertEquals(List.of(d.resolve("summary.md")), r.renderSummaries(results()));
        assertEquals(List.of(), r.renderSummaries(results()));
        Files.setLastModifiedTime(d.resolve("run.json"), FileTime.fromMillis(System.currentTimeMillis() + 60_000));
        assertEquals(List.of(d.resolve("summary.md")), r.renderSummaries(results().resolve("swe")));
        assertEquals(List.of(), r.renderSummaries(results().resolve("nothing-here")));
    }

    @Test
    void aggregateWithoutScoredBatchIsNull() throws IOException {
        Files.createDirectories(results().resolve("swe/20261120-100000-b01"));
        Files.writeString(results().resolve("swe/20261120-100000-b01/summary.md"), "# running\n");
        assertNull(BenchIndex.aggregateBatches(results().resolve("swe"), "20261120-100000"));
    }
}
