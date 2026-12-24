package org.kendar.llm.evalrunner.report;

/**
 * One run found under {@code eval/results}.
 *
 * @param batched  {@code <bench>/<stamp>-bNN} or {@code {mini,opencode}/<stamp>/batch-NN}; false for a single run folder
 * @param batches  batch folders on disk (0 for a single run)
 * @param planned  batches planned in {@code <bench>/<stamp>/run.json} (harness-bench), null without a plan
 * @param scored   batches with a result line
 * @param complete every expected batch has a result
 * @param isFinal  complete and every batch final
 * @param recorded already a line of {@code eval/results.json}
 * @param levels   the requested levels of a harness-bench run ({@code base} for runs from before the levels); null elsewhere
 */
public record RunEntry(String bench, String harness, String stamp, boolean batched, int batches, Integer planned,
                       int scored, boolean complete, boolean isFinal, boolean recorded, String levels) {
}
