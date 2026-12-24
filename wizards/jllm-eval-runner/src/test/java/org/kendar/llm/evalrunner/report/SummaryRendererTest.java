package org.kendar.llm.evalrunner.report;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SummaryRendererTest {
    static List<TaskRow> rows() {
        return List.of(
                new TaskRow("b", true, "completed", 3, 0.5, 60000, List.of(), null, 1, 0, null, null, 0, 0, 0, 0, 0, null, 0, 0, null, null),
                new TaskRow("a", true, "completed", 9, 2.5, 0, List.of("cost 2.5 > cap 2"), null, 1, 0, null, null, 0, 0, 0, 0, 0, null, 0, 0, null, null),
                new TaskRow("c", false, "max_turns", 50, 1.0, 0, List.of(), null, 1, 0, null, null, 0, 0, 0, 0, 0, null, 0, 0, null, null),
                new TaskRow("d", null, "missing", 0, 0, 0, List.of(), "container failed | x", 1, 0, null, null, 0, 0, 0, 0, 0, null, 0, 0, null, null));
    }

    static RunInfo info(String label, long unfinished) {
        var params = Fixtures.JSON.createObjectNode();
        params.putObject("limits").put("max_turns", 50);
        return new RunInfo("swe", "r1", "2026-11-20T10:00:00", "anthropic/claude-sonnet-5-5", "jllm", "abc123def4567890", params, label,
                unfinished, false, false, null);
    }

    @Test
    void harnessBenchShowsTheLevels() {
        var params = Fixtures.JSON.createObjectNode().put("levels", "base + lev1");
        RunInfo hb = new RunInfo("harness-bench", "r1", "2026-12-21T10:00:00", "anthropic/claude-haiku-5-5", "jllm", "abc", params,
                "Passed", 0, false, false, 10L);
        List<TaskRow> rows = List.of(
                new TaskRow("a", true, "completed", 1, 0, 0, List.of(), null, 1, 0, null, null, 0, 0, 0, 0, 0, null, 0, 0, null, "base"),
                new TaskRow("b", false, "completed", 1, 0, 0, List.of(), null, 1, 0, null, null, 0, 0, 0, 0, 0, null, 0, 0, null, "lev1"));
        String md = SummaryRenderer.render(hb, rows);
        assertTrue(md.contains("- Harness: jllm\n- Thinking level: unknown\n- Levels: base + lev1\n"), md);
        assertTrue(md.contains("| Task | Level | Result |"), md);
        assertTrue(md.contains("| a | base | pass |") && md.contains("| b | lev1 | fail |"), md);
        assertTrue(md.contains("### Level lev1"), md);
        RunInfo old = new RunInfo("harness-bench", "r0", "", "m", "jllm", "", null, "Passed", 0, false, false, null);
        assertTrue(SummaryRenderer.render(old, List.of(TaskRow.of("a", true, "completed"))).contains("- Levels: base\n"));
    }

    @Test
    void totalsCountOverCapAsFail() {
        Totals t = Totals.of(rows());
        assertEquals(List.of(4, 1, 1, 1), List.of(t.tasks(), t.passed(), t.overCap(), t.errors()));
        assertEquals(4.0, t.costUsd());
        assertEquals(0.25, t.passRate());
    }

    @Test
    void render() {
        String md = SummaryRenderer.render(info("Passed", 0), rows());
        assertTrue(md.contains("- Passed: 1/4 (25.0%)\n"), md);
        assertTrue(md.contains("- Status: final\n"));
        assertTrue(md.contains("- Duration: - (wall clock)\n"));
        assertTrue(md.contains("- Cost: 4.0000 USD (1.0000 per task)\n"));
        assertTrue(md.contains("| limits.max_turns | 50 |"));
        assertTrue(md.contains("| a | fail | completed | 9 | 2.5000 | 0 |  | 0 | cost 2.5 > cap 2 |"));
        assertTrue(md.contains("| b | pass | completed | 3 | 0.5000 | 60 |"));
        assertTrue(md.contains("| d | error | missing |"));
        assertTrue(md.contains("container failed \\| x"));
        assertTrue(md.indexOf("| a |") < md.indexOf("| b |"));
    }

    @Test
    void labelStatusAndSetupErrors() {
        List<TaskRow> rs = List.of(
                new TaskRow("a", true, "completed", 0, 0, 0, List.of(), null, 1, 0, 120L, 2L, 0, 0, 0, 0, 0, null, 0, 0, null, null),
                new TaskRow("b", false, "completed", 0, 0, 0, List.of(), null, 1, 0, 0L, 0L, 0, 0, 0, 0, 0, null, 0, 0, null, null),
                new TaskRow("c", null, "setup_error", 0, 0, 0, List.of(), "denied: web_fetch", 1, 2, null, null, 0, 0, 0, 0, 0, null, 0, 0, null, null));
        String md = SummaryRenderer.render(info("Patch", 1), rs);
        assertTrue(md.contains("- Status: incomplete (1 unfinished)"));
        assertTrue(md.contains("- Patch: 1/3") && md.contains("| a | patch |") && md.contains("| b | empty |"));
        assertTrue(md.contains("120 B / 2 files") && md.contains("- Setup errors: c#1 (denied: web_fetch)"));
    }

    @Test
    void statusOfFakeAndCapped() {
        var base = info("Passed", 0);
        assertTrue(new RunInfo("s", "f", "d", "m", "jllm", "c", null, null, 0, false, true, null).status().startsWith("fake"));
        assertTrue(new RunInfo("s", "f", "d", "m", "jllm", "c", null, null, 0, true, false, null).status().startsWith("capped"));
        assertEquals("final", base.status());
    }

    @Test
    void trialStats() {
        List<TaskRow> rs = List.of(trial("a", true, 1), trial("a", false, 2), trial("b", true, 1), trial("b", true, 2),
                trial("c", false, 1), trial("c", false, 2));
        Totals.TrialStats s = Totals.TrialStats.of(rs);
        assertEquals(2, s.k());
        assertEquals(0.5, s.mean());
        assertEquals(2.0 / 3, s.passAtK(), 1e-9);
        assertEquals(1.0 / 3, s.passPowK(), 1e-9);
        assertNull(Totals.TrialStats.of(rows()));
        String md = SummaryRenderer.render(info("Passed", 0), rs);
        assertTrue(md.contains("- Mean passed over 2 trials: 50.0%\n- pass@2: 66.7%; pass^2: 33.3%\n"), md);
        assertTrue(md.contains("| a#2 | fail |"));
    }

    @Test
    void tokens() {
        List<TaskRow> rs = List.of(
                new TaskRow("a", true, "completed", 0, 0, 0, List.of(), null, 1, 0, null, null, 10, 500, 20_000, 1_000, 0, null, 0, 0, null, null),
                new TaskRow("b", false, "completed", 0, 0, 0, List.of(), null, 1, 0, null, null, 10, 300, 30_000, 0, 0, null, 0, 0, null, null));
        assertTrue(SummaryRenderer.render(info("Passed", 0), rs)
                .contains("- Tokens: 51820 total, 25910 per task (input 20, output 800, cache read 50000, cache write 1000)"));
    }

    private static TaskRow trial(String id, boolean passed, int trial) {
        return new TaskRow(id, passed, "c", 0, 0, 0, List.of(), null, trial, 0, null, null, 0, 0, 0, 0, 0, null, 0, 0, null, null);
    }
}
