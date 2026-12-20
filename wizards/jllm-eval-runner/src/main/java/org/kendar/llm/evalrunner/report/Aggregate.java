package org.kendar.llm.evalrunner.report;

import java.util.List;

/**
 * The totals of one run, batched or single, as they are indexed and recorded.
 *
 * @param thinking  thinking tokens (part of the output tokens); null when the run has no such count
 * @param durationS the sum of the task durations in seconds; null when not known
 */
public record Aggregate(String date, String run, int batches, String model, String harness, String status, long passed,
                        long total, Double costUsd, Long tokens, Long thinking, Long durationS, List<String> commits,
                        String link) {
}
