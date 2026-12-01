package org.kendar.llm.workflows;

import org.kendar.llm.harness.llm.Usage;
import org.kendar.llm.harness.run.RunRequest;
import org.kendar.llm.harness.run.RunResult;
import org.kendar.llm.harness.run.RunStatus;

import java.util.Arrays;
import java.util.List;

/** Fake agent loops for the flow tests. */
final class Models {
    private Models() {
    }

    @FunctionalInterface
    interface Answer {
        String apply(RunRequest request) throws Exception;
    }

    /** A loop that answers every task with the text the function returns. */
    static Registry.ModelGateway text(Answer answer) {
        return r -> ok(answer.apply(r));
    }

    static RunResult ok(String text) {
        return new RunResult(text, RunStatus.OK, Usage.ZERO, 1, List.of());
    }

    /** The run of an attended task whose agent called tools that need the user's approval. */
    static RunResult needsApproval(String... tools) {
        return new RunResult("", RunStatus.DENIED, Usage.ZERO, 1, Arrays.stream(tools)
                .map(t -> new RunResult.ToolCall(t, RunResult.Outcome.APPROVAL_REQUIRED, false)).toList());
    }

    /** The run of an unattended task whose agent was denied the tools and answered anyway. */
    static RunResult deniedThenAnswered(String text, String... tools) {
        return new RunResult(text, RunStatus.DENIED, Usage.ZERO, 1, Arrays.stream(tools)
                .map(t -> new RunResult.ToolCall(t, RunResult.Outcome.DENIED, false)).toList());
    }
}
