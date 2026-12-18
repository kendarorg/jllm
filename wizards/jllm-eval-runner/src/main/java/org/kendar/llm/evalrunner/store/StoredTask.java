package org.kendar.llm.evalrunner.store;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;

/**
 * One task result of a run, as one line of {@code eval/data/<half>.<eval>.detail.jsonl}: one task trial, or one case
 * with its trials counted ({@code trials}, {@code passes}).
 *
 * @param result pass, fail or error (not scored)
 * @param trials trials counted in this line; null: one
 * @param passes passed trials of {@code trials}; null: from the result
 * @param extra  eval-specific fields (an object), shown as extra columns
 */
public record StoredTask(String run, String task, int trial, String result, String outcome, Integer turns,
                         Double costUsd, Long durationMs, Long tokensIn, Long tokensOut, Long cacheRead,
                         Long cacheWrite, Integer trials, Integer passes, JsonNode extra) {

    public static final String PASS = "pass";
    public static final String FAIL = "fail";
    public static final String ERROR = "error";

    public StoredTask {
        outcome = outcome == null ? "" : outcome;
        extra = extra == null ? JsonNodeFactory.instance.objectNode() : extra;
        trial = Math.max(trial, 1);
    }

    /** Scored trials of this line: 0 for an error. */
    public int scoredTrials() {
        if (ERROR.equals(result)) {
            return 0;
        }
        return trials == null ? 1 : trials;
    }

    /** Passed trials of this line. */
    public int passedTrials() {
        if (passes != null) {
            return passes;
        }
        return PASS.equals(result) ? 1 : 0;
    }

    /** The sum of the four token counts; null when none is known. */
    public Long tokens() {
        if (tokensIn == null && tokensOut == null && cacheRead == null && cacheWrite == null) {
            return null;
        }
        return n(tokensIn) + n(tokensOut) + n(cacheRead) + n(cacheWrite);
    }

    private static long n(Long v) {
        return v == null ? 0 : v;
    }
}
