package org.kendar.llm.evalrunner.report;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** Run folders for the report tests. */
final class Fixtures {
    static final ObjectMapper JSON = new ObjectMapper();

    private Fixtures() {
    }

    static ObjectNode row(String task, Boolean passed, String outcome) {
        ObjectNode r = JSON.createObjectNode();
        r.put("task_id", task);
        if (passed == null) {
            r.putNull("passed");
        } else {
            r.put("passed", passed);
        }
        r.put("outcome", outcome).put("turns", 3).put("cost_usd", 0.0).put("duration_ms", 0);
        r.putArray("over_cap");
        r.putNull("error");
        r.put("trial", 1).put("denied", 0);
        r.putNull("patch_bytes");
        r.putNull("patch_files");
        r.put("tokens_in", 0).put("tokens_out", 0).put("cache_read", 0).put("cache_write", 0);
        return r;
    }

    static ObjectNode report(String bench, String runId, String date, ObjectNode... rows) {
        ObjectNode r = JSON.createObjectNode();
        r.put("benchmark", bench).put("run_id", runId).put("date", date).put("model", "anthropic/claude-sonnet-5-5")
                .put("commit", "abc123def4567890");
        r.putObject("params").putObject("limits").put("max_turns", 50);
        r.put("label", "Passed").put("unfinished", 0).put("capped", false).put("fake", false);
        r.putNull("duration_s");
        ArrayNode a = r.putArray("rows");
        for (ObjectNode x : rows) {
            a.add(x);
        }
        return r;
    }

    /** Writes {@code <results>/<bench>/<runId>/run.json} with the report; returns the run folder. */
    static Path run(Path results, ObjectNode report) throws IOException {
        Path d = results.resolve(report.get("benchmark").asText()).resolve(report.get("run_id").asText());
        Files.createDirectories(d);
        ObjectNode root = JSON.createObjectNode();
        root.putObject("spec").put("trials", 1);
        root.set("report", report);
        JSON.writeValue(d.resolve("run.json").toFile(), root);
        return d;
    }

    static final String SUMMARY = """
            # %1$s run %2$s

            - Status: %3$s
            - Date: 2026-12-14T20:36:21
            - Model: llamacpp/Qwen4-35B-A3B
            - jllm commit: b0b25fc899d47e62068cc7d86feffda67b567a09
            - %4$s: %5$d/%6$d (x)
            - Cost: 0.5000 USD (0.1667 per task)
            - Tokens: 3000 total, 1000 per task (input 100, output 200, cache read 2700, cache write 0)
            - Over a cap (scored as failed): 0
            - Not scored (errors): 0
            """;

    /** An old-style batch folder with only a summary.md. */
    static Path summaryBatch(Path results, String bench, String run, int passed, int total, String status, String label) throws IOException {
        Path d = results.resolve(bench).resolve(run);
        Files.createDirectories(d);
        Files.writeString(d.resolve("summary.md"), SUMMARY.formatted(bench, run, status, label, passed, total));
        return d;
    }

    static String read(Path p) throws IOException {
        return Files.readString(p);
    }
}
