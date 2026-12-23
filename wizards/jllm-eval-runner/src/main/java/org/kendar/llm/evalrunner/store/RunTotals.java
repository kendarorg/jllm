package org.kendar.llm.evalrunner.store;

import org.kendar.llm.evalrunner.report.RunStats;

import java.util.List;

/**
 * The totals of a run. Counts are of task lines (a task trial, or a case); a null value is not known.
 *
 * @param durationS     wall clock of the whole run (of its batches, summed); null when not measured
 * @param avgTaskS      average duration of the task lines that ran and were timed, in seconds
 * @param tokensPerTask average tokens of the task lines that ran and have token counts
 */
public record RunTotals(int tasks, int passed, int errors, int overCap, Double costUsd, Long tokens, Long tokensIn,
                        Long tokensOut, Long cacheRead, Long cacheWrite, Long thinking, Long durationS, Double avgTaskS,
                        Long tokensPerTask) {

    /**
     * Totals of task lines. Averages leave out the lines that never ran ({@link RunStats#NEVER_RAN}) and the lines
     * without the value.
     *
     * @param durationS the measured wall clock, or null
     */
    public static RunTotals of(List<StoredTask> tasks, Long durationS) {
        int passed = 0;
        int errors = 0;
        int over = 0;
        Sum cost = new Sum();
        Sum in = new Sum();
        Sum out = new Sum();
        Sum read = new Sum();
        Sum write = new Sum();
        Sum thinking = new Sum();
        Sum taskMs = new Sum();
        Sum taskTokens = new Sum();
        for (StoredTask t : tasks) {
            passed += StoredTask.PASS.equals(t.result()) ? 1 : 0;
            errors += StoredTask.ERROR.equals(t.result()) ? 1 : 0;
            over += t.extra().path("over_cap").isArray() && !t.extra().path("over_cap").isEmpty() ? 1 : 0;
            cost.add(t.costUsd());
            in.add(t.tokensIn());
            out.add(t.tokensOut());
            read.add(t.cacheRead());
            write.add(t.cacheWrite());
            thinking.add(t.extra().hasNonNull("thinking") ? t.extra().get("thinking").asDouble() : null);
            if (!RunStats.NEVER_RAN.contains(t.outcome())) {
                taskMs.add(t.durationMs());
                taskTokens.add(t.tokens());
            }
        }
        Long tokens = in.seen || out.seen || read.seen || write.seen
                ? in.asLong() + out.asLong() + read.asLong() + write.asLong() : null;
        return new RunTotals(tasks.size(), passed, errors, over, cost.seen ? cost.value : null, tokens,
                in.seenLong(), out.seenLong(), read.seenLong(), write.seenLong(), thinking.seenLong(), durationS,
                taskMs.count == 0 ? null : taskMs.value / 1000.0 / taskMs.count,
                taskTokens.count == 0 ? null : Math.floorDiv(taskTokens.asLong(), taskTokens.count));
    }

    /**
     * These totals with the averages computed again from the run's task lines in the store (for a run whose raw output
     * is gone); tokens per task falls back to the total over the task count when the lines have no token counts.
     */
    public RunTotals withAverages(List<StoredTask> lines) {
        RunTotals of = of(lines, null);
        Long perTask = of.tokensPerTask() != null ? of.tokensPerTask() : tokens == null || tasks == 0 ? null : Math.floorDiv(tokens, tasks);
        return new RunTotals(tasks, passed, errors, overCap, costUsd, tokens, tokensIn, tokensOut, cacheRead, cacheWrite, thinking,
                durationS, of.avgTaskS(), perTask);
    }

    public double passRate() {
        return tasks == 0 ? 0.0 : (double) passed / tasks;
    }

    public Double costPerTask() {
        return costUsd == null || tasks == 0 ? null : costUsd / tasks;
    }

    /** A sum that knows how many values were added. */
    private static final class Sum {
        double value;
        boolean seen;
        int count;

        void add(Number v) {
            if (v != null) {
                value += v.doubleValue();
                seen = true;
                count++;
            }
        }

        long asLong() {
            return Math.round(value);
        }

        Long seenLong() {
            return seen ? asLong() : null;
        }
    }
}
