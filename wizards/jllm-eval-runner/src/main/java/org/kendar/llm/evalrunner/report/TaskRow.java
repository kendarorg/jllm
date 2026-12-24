package org.kendar.llm.evalrunner.report;

import java.util.List;

/**
 * One task trial of a run, as the producers write it in {@code run.json} {@code report.rows}.
 *
 * @param passed null when not scored (error, skipped)
 * @param tokensIn uncached input tokens
 * @param thinking thinking tokens: part of {@code tokensOut}, never added to a total
 * @param thinkingSource how {@code thinking} was obtained: reported, counted or estimated; null when there is none
 * @param calls model calls seen by the trial's proxy
 * @param callsWithUsage of those, the calls that came back with usage data
 * @param harness the token figures the harness reported itself, for comparison; null when there are none
 * @param level the harness-bench level of the task ({@code base}, {@code lev1}, {@code lev2}); null elsewhere and in runs
 *              from before the levels
 */
public record TaskRow(String taskId, Boolean passed, String outcome, long turns, double costUsd, long durationMs,
                      List<String> overCap, String error, long trial, long denied, Long patchBytes, Long patchFiles,
                      long tokensIn, long tokensOut, long cacheRead, long cacheWrite, long thinking, String thinkingSource,
                      long calls, long callsWithUsage, HarnessUsage harness, String level) {

    /**
     * The token figures of a harness, each part as the harness reports it.
     *
     * @param thinking reported apart; whether {@code output} includes it depends on the harness
     */
    public record HarnessUsage(long input, long output, long thinking, long cacheRead, long cacheWrite) {
    }

    public TaskRow {
        overCap = overCap == null ? List.of() : List.copyOf(overCap);
    }

    /** A row with the defaults of the Python dataclass for everything after the outcome. */
    public static TaskRow of(String taskId, Boolean passed, String outcome) {
        return new TaskRow(taskId, passed, outcome, 0, 0.0, 0, List.of(), null, 1, 0, null, null, 0, 0, 0, 0, 0, null, 0, 0, null, null);
    }

    public long tokens() {
        return tokensIn + tokensOut + cacheRead + cacheWrite;
    }

    /** A task over a cap never counts as passed. */
    public boolean countedPass() {
        return Boolean.TRUE.equals(passed) && overCap.isEmpty();
    }
}
