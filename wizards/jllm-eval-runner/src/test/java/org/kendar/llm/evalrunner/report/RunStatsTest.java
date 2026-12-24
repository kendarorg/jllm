package org.kendar.llm.evalrunner.report;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The statistics of a run, the harness of new and old records, and the task-by-task comparison of runs. */
class RunStatsTest {

    @TempDir
    Path tmp;

    private static TaskRow row(String id, Boolean passed, String outcome, long ms, long output, long thinking, String source) {
        return leveled(id, passed, outcome, ms, output, thinking, source, null);
    }

    private static TaskRow leveled(String id, Boolean passed, String outcome, long ms, long output, long thinking, String source,
                                   String level) {
        return new TaskRow(id, passed, outcome, 5, 0.25, ms, List.of(), null, 1, 0, null, null, 100, output, 0, 0, thinking,
                source, 4, 3, null, level);
    }

    @Test
    void severalLevelsGetTheirOwnPassRateAndStatistics() {
        String md = String.join("\n", RunStats.lines(List.of(leveled("a", true, "completed", 10_000, 1, 0, null, "base"),
                leveled("b", false, "completed", 20_000, 1, 0, null, "base"),
                leveled("c", true, "completed", 40_000, 1, 0, null, "lev1"))));
        assertTrue(md.contains("### Level base\n\nPassed: 1/2 (50.0%); not scored (errors): 0"), md);
        assertTrue(md.contains("### Level lev1\n\nPassed: 1/1 (100.0%)"), md);
        assertTrue(md.contains("#### Level lev1: all tasks"), md);
        assertTrue(md.contains("| Duration s | 1 | 40 | 40 | 40 (c) | 40 (c) |"), md);
        String one = String.join("\n", RunStats.lines(List.of(leveled("a", true, "completed", 0, 1, 0, null, "base"))));
        assertTrue(!one.contains("### Level"), "one level: no per-level section");
    }

    @Test
    void minimumAndMaximumNameTheirTaskAndErrorsAreLeftOut() {
        String md = String.join("\n", RunStats.lines(List.of(row("slow", false, "max_turns", 90_000, 900, 500, "reported"),
                row("quick", false, "completed", 10_000, 300, 100, "estimated"),
                row("crashed", null, "infrastructure_error", 0, 0, 0, null))));
        assertTrue(md.contains("| Duration s | 2 | 100 | 50 | 10 (quick) | 90 (slow) |"), md);
        assertTrue(md.contains("| Thinking tokens | 2 | 600 | 300 | 100 (quick) | 500 (slow) |"), md);
        assertTrue(md.contains("### Passed tasks\n\nnone"), md);
        assertTrue(!md.contains("crashed"), md);
        assertTrue(md.contains("Thinking sources: 1 tasks reported, 0 counted, 1 estimated. Model calls with usage data: 6/8 (75.0%)"), md);
    }

    @Test
    void thinkingIsNotAddedOnTopOfOutput() {
        TaskRow r = row("a", true, "completed", 0, 900, 500, "reported");
        assertEquals(1000, r.tokens());
        assertTrue(String.join("\n", RunStats.lines(List.of(r))).contains("| Tokens (thinking included) | 1 | 1000 |"));
    }

    @Test
    void theHarnessComesFromTheBracketedNameElseJllm() {
        assertEquals("opencode", HarnessName.of("anthropic/haiku [opencode]"));
        assertEquals("anthropic/haiku", HarnessName.model("anthropic/haiku [opencode]"));
        assertEquals("jllm", HarnessName.of("anthropic/haiku"));
    }

    private void run(String id, String task1, String task2) throws Exception {
        Path dir = Files.createDirectories(tmp.resolve(id));
        Files.writeString(dir.resolve("run.json"), """
                {"report": {"benchmark": "harness-bench", "run_id": "%s", "model": "m", "harness": "jllm", "rows": [
                  {"task_id": "t1", "passed": %s, "trial": 1}, {"task_id": "t2", "passed": %s, "trial": 1}]}}
                """.formatted(id, task1, task2));
    }

    @Test
    void comparisonSeparatesTasksThatFailEverywhere() throws Exception {
        run("a", "false", "true");
        run("s-b01", "false", "false");
        String md = RunCompare.render(tmp, List.of("a", "s"));
        assertTrue(md.contains("## Fail in every run (setup or environment): 1\n\n- t1"), md);
        assertTrue(md.contains("## Fail only in some runs (model or harness): 1\n\n- t2"), md);
        assertTrue(md.contains("| t2 | pass | fail |"), md);
        assertThrows(IllegalArgumentException.class, () -> RunCompare.render(tmp, List.of("a")));
        assertThrows(IllegalArgumentException.class, () -> RunCompare.render(tmp, List.of("a", "missing")));
    }
}
