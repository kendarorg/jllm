package org.kendar.llm.evalrunner.report;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;

/**
 * The header of one run, as the producers write it in {@code run.json} {@code report}.
 *
 * @param date       ISO date-time of the start
 * @param model      the model only
 * @param harness    the agent that ran the tasks: jllm, opencode, mini
 * @param params     nested parameters (an object)
 * @param label      Passed, Patch or Resolved
 * @param unfinished tasks not run (yet): the run is incomplete and not final
 * @param capped     a cost cap was set: never a benchmark result
 * @param fake       no model: kept out of the benchmark index
 * @param durationS  wall-clock seconds of the whole run; null when not measured
 */
public record RunInfo(String benchmark, String runId, String date, String model, String harness, String commit, JsonNode params,
                      String label, long unfinished, boolean capped, boolean fake, Long durationS) {

    /** The thinking level of the run: its thinking parameter, else the tuning's; "unknown" when the run recorded none. */
    public String thinkingLevel() {
        String v = params.path("thinking").asText("");
        if (v.isEmpty()) {
            v = params.path("tuning").path("thinking").asText("");
        }
        return v.isEmpty() ? "unknown" : v;
    }

    public RunInfo {
        params = params == null ? JsonNodeFactory.instance.objectNode() : params;
        label = label == null ? "Passed" : label;
    }

    public String status() {
        if (unfinished != 0) {
            return "incomplete (" + unfinished + " unfinished)";
        }
        if (fake) {
            return "fake (not a benchmark result)";
        }
        return capped ? "capped (not a benchmark result)" : "final";
    }
}
