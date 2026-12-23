package org.kendar.llm.evalrunner.report;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MiniScoreTest {
    @TempDir
    Path tmp;

    private Path batch() throws IOException {
        Path b = Files.createDirectories(tmp.resolve("eval/results/mini/20261217-090000/batch-01"));
        Files.writeString(b.resolve("preds.json"), "{\"django__django-1\": {\"model_patch\": \"diff \\u00e9\\n\"}, "
                + "\"astropy__astropy-2\": {\"model_patch\": null}, \"sympy__sympy-3\": {}}");
        Path d = Files.createDirectories(b.resolve("django__django-1"));
        Files.writeString(d.resolve("django__django-1.traj.json"), """
                {"messages": [
                  {"extra": {"response": {"usage": {"prompt_tokens": 1000, "completion_tokens": 50,
                     "prompt_tokens_details": {"cached_tokens": 600}, "cache_creation_input_tokens": 100}}}},
                  {"usage": {"input_tokens": 10, "output_tokens": 5, "cache_read_input_tokens": 20}},
                  {"role": "user"},
                  {"extra": {"response": null}, "usage": {"prompt_tokens": 5, "completion_tokens": 1, "prompt_tokens_details": null}}
                ]}""");
        Path a = Files.createDirectories(b.resolve("astropy__astropy-2"));
        Files.writeString(a.resolve("tokens.json"), "{\"input\": 7, \"output\": 8, \"cache_read\": 9}");
        return b;
    }

    @Test
    void predictionsAsJsonLines() throws IOException {
        Path b = batch();
        List<String> ids = new MiniScore(tmp, false).writePredictions(b, "anthropic/claude-haiku-5-5");
        assertEquals(List.of("django__django-1", "astropy__astropy-2", "sympy__sympy-3"), ids);
        assertEquals("""
                {"instance_id": "django__django-1", "model_name_or_path": "anthropic/claude-haiku-5-5", "model_patch": "diff \\u00e9\\n"}
                {"instance_id": "astropy__astropy-2", "model_name_or_path": "anthropic/claude-haiku-5-5", "model_patch": ""}
                {"instance_id": "sympy__sympy-3", "model_name_or_path": "anthropic/claude-haiku-5-5", "model_patch": ""}
                """, Files.readString(b.resolve("predictions.jsonl")));
    }

    @Test
    void harnessCommandAndEnvironment() throws IOException {
        Path b = batch();
        MiniScore.HarnessCall c = new MiniScore(tmp, false).harnessCommand(b.resolve("predictions.jsonl"), MiniScore.runId(b), "uv", "D/x", "test", 2, List.of("a", "b"));
        assertEquals(List.of("uv", "run", "--project", tmp.resolve("eval").resolve("jllm-swe").toString(), "python", "-m",
                "swebench.harness.run_evaluation", "--dataset_name", "D/x", "--split", "test", "--predictions_path",
                b.toAbsolutePath().resolve("predictions.jsonl").toString(), "--max_workers", "2", "--run_id",
                "20261217-090000-batch-01", "--cache_level", "env", "--instance_ids", "a", "b"), c.command());
        assertEquals("1", c.env().get("PYTHONUTF8"));
        // every OS: the decode fix; no winshim off Windows
        assertTrue(c.env().get("PYTHONPATH").startsWith(tmp.resolve("eval/jllm-swe/harnessfix").toString() + File.pathSeparator));
        assertEquals(b.toAbsolutePath(), c.cwd());
        MiniScore.HarnessCall w = new MiniScore(tmp, true).harnessCommand(b.resolve("predictions.jsonl"), MiniScore.runId(b), "uv", "D", "test", 1, List.of());
        assertFalse(w.command().contains("--instance_ids"));
        assertTrue(w.env().get("PYTHONPATH").startsWith(tmp.resolve("eval/jllm-swe/harnessfix").toString() + File.pathSeparator
                + tmp.resolve("eval/jllm-swe/winshim") + File.pathSeparator));
    }

    @Test
    void scoreAndSummaryFromReportAndTrajectories() throws IOException {
        Path b = batch();
        assertTrue(MiniScore.writeScore(b, "mini-SWE-agent", "m", "D", "test").isEmpty()); // no harness report yet
        Files.writeString(b.resolve("m.20261217-090000-batch-01.json"), "{\"resolved_ids\": [\"django__django-1\", \"sympy__sympy-3\"]}");
        Path summary = MiniScore.writeScore(b, "mini-SWE-agent", "m", "D", "test").orElseThrow();
        assertEquals("""
                # mini-SWE-agent run 20261217-090000-batch-01

                - Model: m
                - Dataset: D (test)
                - Instances with a prediction: 3
                - Resolved: 2/3 (66.7%)
                - Tokens: 1105 total, 368 per instance ({'input': 312, 'output': 64, 'cache_read': 629, 'cache_creation': 100})

                | Instance | Result |
                |---|---|
                | django__django-1 | resolved |
                | astropy__astropy-2 | unresolved |
                | sympy__sympy-3 | resolved |
                """, Files.readString(summary));
        var score = Fixtures.JSON.readTree(b.resolve("score.json").toFile());
        assertEquals("20261217-090000-batch-01", score.get("run_id").asText());
        assertEquals(3, score.get("instances").size());
        // re-rendered from score.json by the reports
        Files.delete(summary);
        new Reports(tmp.resolve("eval/results")).renderSummaries(tmp.resolve("eval/results"), null);
        assertTrue(Files.readString(summary).contains("- Resolved: 2/3 (66.7%)"));
    }

    @Test
    void trajectoryThinkingFromTheReasoningTokens() throws IOException {
        JsonNode traj = RunReport.JSON.readTree("""
                {"messages": [
                  {"extra": {"response": {"usage": {"completion_tokens": 50, "completion_tokens_details": {"reasoning_tokens": 30}}}}},
                  {"usage": {"output_tokens": 5, "output_tokens_details": {"reasoning_tokens": 4}}},
                  {"usage": {"completion_tokens": 7}},
                  {"role": "user"}
                ]}""");
        assertEquals(34, MiniScore.trajThinking(traj));
        assertEquals(0, MiniScore.trajThinking(RunReport.JSON.createObjectNode()));
    }

    @Test
    void pruneCommands() throws IOException {
        assertEquals("swebench/sweb.eval.x86_64.django_1776_django-11790:latest", MiniScore.imageKey("django__django-11790"));
        assertEquals(List.of("docker", "rmi", "swebench/sweb.eval.x86_64.astropy_1776_astropy-2:latest"),
                MiniScore.pruneCommands(batch(), "docker").get(1));
    }
}
