package org.kendar.llm.harness.run;

import java.time.Duration;
import java.util.List;
import java.util.Set;

/**
 * One synchronous run of the agent loop, see {@link AgentRuns#execute}. Nobody can answer a question during it: a tool
 * call that would ask is not put to anybody. With {@link Approvals#DENY} it is denied (the model gets the denial and
 * goes on), exactly as for an unattended role; with {@link Approvals#COLLECT} it is not run and reported to the caller.
 *
 * @param user      the user the run is for (their chat, their role's tools and permissions); null = no user
 * @param agent     the agent definition to run (its prompt, tools and model); null = the general agent. At least one of
 *                  {@code user} and {@code agent} is named
 * @param system    instructions that go before the prompt; null = none
 * @param prompt    what to do
 * @param tools     tools the run may use: null = those of the agent (an agent that lists none may use every tool its
 *                  user's role allows); empty = none (one plain completion); {@code ["*"]} = every tool the user's role
 *                  allows; otherwise those names. The user's role and disabled tools can only narrow it
 * @param approved  tools the user already allowed for the run's chat, so a call to them needs no question; null = none
 * @param approvals what happens to a call that would need an approval; null = {@link Approvals#DENY}
 * @param title     names the chat of the run; runs with the same user and title share one chat. Null = a fresh chat,
 *                  named after the prompt
 * @param maxTurns  the turn budget of the run (model turns plus script tool calls divided by the inner call ratio);
 *                  null = the harness {@code maxTurns}
 * @param timeout   wall clock limit of the whole run, required; when it passes the run is cancelled (sub-agents and
 *                  scripts included) and the result is {@link RunStatus#TIMEOUT}
 * @param toolLimit the flow's narrowing of the tools, see {@link ToolLimit}: the run, its sub-agents and the calls of its
 *                  scripts can use only the tools it lets through, whatever {@code tools} lists; null = none
 */
public record RunRequest(String user, String agent, String system, String prompt, List<String> tools,
                         Set<String> approved, Approvals approvals, String title, Integer maxTurns, Duration timeout, ToolLimit toolLimit) {

    /** What happens to a tool call that would need an approval nobody can give now. */
    public enum Approvals {
        /** The call is denied, the model gets the denial as the tool result and goes on. */
        DENY,
        /**
         * The call is not run and is listed as {@link RunResult.Outcome#APPROVAL_REQUIRED}; the run ends as
         * {@link RunStatus#DENIED} so the caller can ask the user and run again with the tool in {@code approved}.
         */
        COLLECT
    }

    public RunRequest {
        boolean noUser = user == null || user.isBlank();
        boolean noAgent = agent == null || agent.isBlank();
        if (noUser && noAgent) throw new IllegalArgumentException("A run names a user or an agent");
        user = noUser ? null : user;
        agent = noAgent ? null : agent;
        system = system == null || system.isBlank() ? null : system;
        if (prompt == null || prompt.isBlank()) throw new IllegalArgumentException("A run needs a prompt");
        tools = tools == null ? null : List.copyOf(tools);
        approved = approved == null ? Set.of() : Set.copyOf(approved);
        approvals = approvals == null ? Approvals.DENY : approvals;
        title = title == null || title.isBlank() ? null : title;
        toolLimit = toolLimit == null || toolLimit.isNone() ? null : toolLimit;
        if (maxTurns != null && maxTurns <= 0) throw new IllegalArgumentException("maxTurns must be positive");
        if (timeout == null || timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("A run needs a positive timeout");
        }
    }

    /** A run for a user or an agent: no extra tools, approvals denied, a fresh chat. */
    public static RunRequest of(String user, String agent, String prompt, Integer maxTurns, Duration timeout) {
        return new RunRequest(user, agent, null, prompt, null, null, null, null, maxTurns, timeout, null);
    }
}
