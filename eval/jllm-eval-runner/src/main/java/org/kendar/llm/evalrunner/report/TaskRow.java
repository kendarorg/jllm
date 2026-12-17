package org.kendar.llm.evalrunner.report;

import java.util.List;

/**
 * One task trial of a run, as the producers write it in {@code run.json} {@code report.rows}.
 *
 * @param passed null when not scored (error, skipped)
 * @param tokensIn uncached input tokens
 */
public record TaskRow(String taskId, Boolean passed, String outcome, long turns, double costUsd, long durationMs,
                      List<String> overCap, String error, long trial, long denied, Long patchBytes, Long patchFiles,
                      long tokensIn, long tokensOut, long cacheRead, long cacheWrite) {

    public TaskRow {
        overCap = overCap == null ? List.of() : List.copyOf(overCap);
    }

    /** A row with the defaults of the Python dataclass for everything after the outcome. */
    public static TaskRow of(String taskId, Boolean passed, String outcome) {
        return new TaskRow(taskId, passed, outcome, 0, 0.0, 0, List.of(), null, 1, 0, null, null, 0, 0, 0, 0);
    }

    public long tokens() {
        return tokensIn + tokensOut + cacheRead + cacheWrite;
    }

    /** A task over a cap never counts as passed. */
    public boolean countedPass() {
        return Boolean.TRUE.equals(passed) && overCap.isEmpty();
    }
}
