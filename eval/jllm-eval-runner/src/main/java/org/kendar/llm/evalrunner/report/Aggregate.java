package org.kendar.llm.evalrunner.report;

import java.util.List;

/**
 * The aggregate of one whole run (all its batches) as it goes to the indexes and {@code eval/results.json}.
 *
 * @param costUsd null when the harness does not measure cost
 * @param tokens  null when no batch reported tokens
 * @param link    the link of the run row, relative to the benchmark folder (jllm / harness-bench) or to {@code eval/}
 */
public record Aggregate(String date, String run, int batches, String model, String status, long passed, long total,
                        Double costUsd, Long tokens, List<String> commits, String link) {

    public Aggregate {
        commits = List.copyOf(commits);
    }
}
