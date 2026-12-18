package org.kendar.llm.evalrunner.report;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Totals of the rows of a run. */
public record Totals(int tasks, int passed, double costUsd, int overCap, int errors, long tokensIn, long tokensOut,
                     long cacheRead, long cacheWrite, long thinking, long durationMs) {

    public static Totals of(List<TaskRow> rows) {
        int passed = 0;
        int over = 0;
        int errors = 0;
        FloatSum cost = new FloatSum();
        long in = 0;
        long out = 0;
        long read = 0;
        long write = 0;
        long thinking = 0;
        long duration = 0;
        for (TaskRow r : rows) {
            passed += r.countedPass() ? 1 : 0;
            over += r.overCap().isEmpty() ? 0 : 1;
            errors += r.passed() == null ? 1 : 0;
            cost.add(r.costUsd());
            in += r.tokensIn();
            out += r.tokensOut();
            read += r.cacheRead();
            write += r.cacheWrite();
            thinking += r.thinking();
            duration += r.durationMs();
        }
        return new Totals(rows.size(), passed, cost.value(), over, errors, in, out, read, write, thinking, duration);
    }

    public long tokens() {
        return tokensIn + tokensOut + cacheRead + cacheWrite;
    }

    public long tokensPerTask() {
        return tasks == 0 ? 0 : Math.floorDiv(tokens(), tasks);
    }

    public double passRate() {
        return tasks == 0 ? 0.0 : (double) passed / tasks;
    }

    public double costPerTask() {
        return tasks == 0 ? 0.0 : costUsd / tasks;
    }

    /**
     * Over the trials of each task: mean pass rate, pass@k (any trial passed) and pass^k (all trials passed); null when
     * every task has a single trial.
     */
    public record TrialStats(int k, double mean, double passAtK, double passPowK) {

        public static TrialStats of(List<TaskRow> rows) {
            Map<String, List<Boolean>> per = new LinkedHashMap<>();
            for (TaskRow r : rows) {
                if (r.passed() != null) {
                    per.computeIfAbsent(r.taskId(), k -> new ArrayList<>()).add(r.countedPass());
                }
            }
            int k = per.values().stream().mapToInt(List::size).max().orElse(0);
            if (k < 2) {
                return null;
            }
            int n = per.size();
            FloatSum mean = new FloatSum(); // summed in insertion order, as Python does
            int any = 0;
            int all = 0;
            for (List<Boolean> v : per.values()) {
                long yes = v.stream().filter(b -> b).count();
                mean.add((double) yes / v.size());
                any += yes > 0 ? 1 : 0;
                all += yes == v.size() && v.size() == k ? 1 : 0;
            }
            return new TrialStats(k, mean.value() / n, (double) any / n, (double) all / n);
        }
    }
}
