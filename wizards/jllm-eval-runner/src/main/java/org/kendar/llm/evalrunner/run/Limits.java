package org.kendar.llm.evalrunner.run;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Per-task and per-run caps. The turn and time caps go to the CLI ({@code --max-turns}, {@code --timeout}). The CLI has
 * no cost cap of its own, so the cost cap is applied to the result: a task whose cost exceeds
 * {@code maxTaskCostUsd} is scored as failed, and a run stops starting tasks once {@code maxRunCostUsd} is spent.
 *
 * @param maxTaskCostUsd null: no cap
 * @param maxRunCostUsd  null: no cap
 */
public record Limits(int maxTurns, int timeoutSec, Double maxTaskCostUsd, Double maxRunCostUsd) {

    public Limits {
        if (maxTurns <= 0) {
            throw new IllegalArgumentException("max_turns must be positive");
        }
        if (timeoutSec <= 0) {
            throw new IllegalArgumentException("timeout_sec must be positive");
        }
        if (maxTaskCostUsd != null && maxTaskCostUsd <= 0) {
            throw new IllegalArgumentException("max_task_cost_usd must be positive when set");
        }
        if (maxRunCostUsd != null && maxRunCostUsd <= 0) {
            throw new IllegalArgumentException("max_run_cost_usd must be positive when set");
        }
    }

    public ObjectNode toJson() {
        ObjectNode o = JsonNodeFactory.instance.objectNode();
        o.put("max_turns", maxTurns);
        o.put("timeout_sec", timeoutSec);
        o.put("max_task_cost_usd", maxTaskCostUsd);
        o.put("max_run_cost_usd", maxRunCostUsd);
        return o;
    }
}
