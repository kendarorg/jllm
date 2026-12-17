package org.kendar.llm.evalrunner.store;

import java.util.List;

/**
 * The totals of a run. Counts are of task lines (a task trial, or a case); a null value is not known.
 *
 * @param durationS wall clock of the whole run when measured, else the sum of the task durations
 */
public record RunTotals(int tasks, int passed, int errors, int overCap, Double costUsd, Long tokens, Long tokensIn,
                        Long tokensOut, Long cacheRead, Long cacheWrite, Long thinking, Long durationS) {

    /** Totals of task lines; {@code durationS} when known, else the sum of the task durations. */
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
        Sum duration = new Sum();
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
            duration.add(t.durationMs());
        }
        Long tokens = in.seen || out.seen || read.seen || write.seen
                ? in.asLong() + out.asLong() + read.asLong() + write.asLong() : null;
        return new RunTotals(tasks.size(), passed, errors, over, cost.seen ? cost.value : null, tokens,
                in.seenLong(), out.seenLong(), read.seenLong(), write.seenLong(), thinking.seenLong(),
                durationS != null ? durationS : duration.seen ? duration.asLong() / 1000 : null);
    }

    public double passRate() {
        return tasks == 0 ? 0.0 : (double) passed / tasks;
    }

    public Long tokensPerTask() {
        return tokens == null || tasks == 0 ? null : Math.floorDiv(tokens, tasks);
    }

    public Double costPerTask() {
        return costUsd == null || tasks == 0 ? null : costUsd / tasks;
    }

    /** A sum that knows whether any value was added. */
    private static final class Sum {
        double value;
        boolean seen;

        void add(Number v) {
            if (v != null) {
                value += v.doubleValue();
                seen = true;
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
