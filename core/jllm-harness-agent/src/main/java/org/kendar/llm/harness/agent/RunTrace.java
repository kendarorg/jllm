package org.kendar.llm.harness.agent;

import com.fasterxml.jackson.databind.JsonNode;
import org.kendar.llm.harness.run.RunResult;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** What a synchronous run records on the way: its tool calls and the turns it used. */
final class RunTrace {
    private final List<RunResult.ToolCall> calls = Collections.synchronizedList(new ArrayList<>());
    private final Map<String, String> pending = new HashMap<>();
    /** Calls announced as needing an approval nobody could give, by tool; their result is not a plain denial. */
    private final Map<String, Integer> unapproved = new HashMap<>();
    volatile int turns;

    void event(String type, JsonNode data) {
        if ("tool_call".equals(type)) {
            synchronized (pending) {
                pending.put(data.path("id").asText(), data.path("name").asText(""));
            }
        } else if ("approval_unavailable".equals(type)) {
            synchronized (pending) {
                unapproved.merge(data.path("tool").asText(""), 1, Integer::sum);
            }
        } else if ("tool_result".equals(type)) {
            String name;
            synchronized (pending) {
                name = pending.remove(data.path("id").asText());
            }
            if (name == null) name = data.path("name").asText("");
            boolean needsApproval = false;
            if (data.path("denied").asBoolean(false)) {
                synchronized (pending) {
                    int n = unapproved.getOrDefault(name, 0);
                    if (n > 0) {
                        needsApproval = true;
                        if (n == 1) unapproved.remove(name);
                        else unapproved.put(name, n - 1);
                    }
                }
            }
            RunResult.Outcome outcome = needsApproval ? RunResult.Outcome.APPROVAL_REQUIRED
                    : data.path("denied").asBoolean(false) ? RunResult.Outcome.DENIED
                    : data.path("isError").asBoolean(false) ? RunResult.Outcome.ERROR : RunResult.Outcome.OK;
            calls.add(new RunResult.ToolCall(name, outcome, data.hasNonNull("parent")));
        }
    }

    List<RunResult.ToolCall> calls() {
        synchronized (calls) {
            return List.copyOf(calls);
        }
    }
}
