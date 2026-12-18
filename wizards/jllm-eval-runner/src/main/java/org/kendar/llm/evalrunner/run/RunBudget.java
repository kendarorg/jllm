package org.kendar.llm.evalrunner.run;

import org.kendar.llm.evalrunner.report.PyFmt;

import java.util.ArrayList;
import java.util.List;

/** Running total over a run; {@link #exhausted()} turns true once the run cap is reached. Thread-safe. */
public final class RunBudget {

    private final Limits limits;
    private double spentUsd;
    private int tasks;
    private final List<String> overCap = new ArrayList<>();

    public RunBudget(Limits limits) {
        this.limits = limits;
    }

    /** Reasons why a task broke a cap; empty when it stayed within all of them. */
    public static List<String> violations(JllmResult result, Limits limits) {
        List<String> out = new ArrayList<>();
        if (limits.maxTaskCostUsd() != null && result.costUsd() > limits.maxTaskCostUsd()) {
            out.add("cost " + PyFmt.fixed(result.costUsd(), 4) + " USD > cap "
                    + PyFmt.fixed(limits.maxTaskCostUsd(), 4) + " USD");
        }
        if (result.turns() > limits.maxTurns()) {
            out.add("turns " + result.turns() + " > cap " + limits.maxTurns());
        }
        return out;
    }

    /** Adds a cost spent before (a resumed run). */
    public synchronized void spent(double usd) {
        spentUsd += usd;
    }

    public synchronized List<String> record(String taskId, JllmResult result) {
        List<String> v = violations(result, limits);
        tasks++;
        spentUsd += result.costUsd();
        if (!v.isEmpty()) {
            overCap.add(taskId);
        }
        return v;
    }

    /** Checked before each task start. */
    public synchronized boolean exhausted() {
        return limits.maxRunCostUsd() != null && spentUsd >= limits.maxRunCostUsd();
    }

    public synchronized double spentUsd() {
        return spentUsd;
    }

    public synchronized int tasks() {
        return tasks;
    }
}
