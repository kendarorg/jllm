package org.kendar.llm.harness.run;

import org.kendar.llm.harness.llm.Usage;

import java.util.List;

/**
 * The outcome of a synchronous run.
 *
 * @param text      the final answer; for {@link RunStatus#ERROR} the failure message when the agent produced no text
 * @param status    how the run ended
 * @param usage     tokens spent by the agent (sub-agents included)
 * @param turns     model turns used
 * @param toolCalls every tool call in order, scripts' inner calls included, with how each ended
 */
public record RunResult(String text, RunStatus status, Usage usage, int turns, List<ToolCall> toolCalls) {

    public RunResult {
        text = text == null ? "" : text;
        toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
    }

    /** One tool call of a run. */
    public record ToolCall(String tool, Outcome outcome, boolean inner) {
    }

    /**
     * How a tool call ended: it ran, it failed, it was denied (a hook, a rule, the role, or no one to ask), or, in a run
     * with {@link RunRequest.Approvals#COLLECT}, it would have needed an approval and was not run.
     */
    public enum Outcome { OK, ERROR, DENIED, APPROVAL_REQUIRED }

    /** The tools of the calls that needed an approval, each once, in the order they were called. */
    public List<String> approvalsNeeded() {
        return toolCalls.stream().filter(c -> c.outcome() == Outcome.APPROVAL_REQUIRED).map(ToolCall::tool).distinct()
                .toList();
    }
}
