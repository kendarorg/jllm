package org.kendar.llm.harness.run;

/** How a synchronous run ended. */
public enum RunStatus {
    /** The agent gave its final answer. Denied calls it recovered from are listed in the tool calls. */
    OK,
    /** The turn budget ran out before a final answer. */
    TURN_LIMIT,
    /** The wall clock timeout passed; the run was cancelled. */
    TIMEOUT,
    /** The run ended because of a denial: its last tool call was denied and it did not complete, or no call ran. With COLLECT approvals: a call needed an approval (see {@link RunResult#approvalsNeeded()}). */
    DENIED,
    /** The run failed, was cut off, refused, or stopped repeating itself; {@code text} holds what there is. */
    ERROR
}
