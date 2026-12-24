package org.kendar.llm.harness.run;

import java.util.Map;

/**
 * The host's agent loop for outsiders (a flow task, an embedding application): synchronous runs, and the cheap model
 * for closed questions. Plugins find it as a service of the host.
 */
public interface AgentRuns {

    /**
     * Runs one task to its end in a chat of the request's user and returns what happened.
     *
     * @throws IllegalArgumentException                                    when the named agent is unknown
     * @throws org.kendar.llm.harness.auth.LoginRequiredException          when the run's user has no credential for the model
     */
    RunResult execute(RunRequest request);

    /**
     * Whether the named agent definition itself lists tools (null = the general agent). A caller that wants the agent
     * loop only for such an agent, or for an explicit tool list, asks this and sends an empty tool list otherwise.
     *
     * @throws IllegalArgumentException when the named agent is unknown
     */
    boolean agentListsTools(String agent);

    /**
     * One short plain answer to a closed question, from the host's cheap model (the main model when there is none).
     *
     * @param principal the user the question is asked for: the model call uses that user's credential; null = none
     */
    String classify(String principal, String system, String user) throws Exception;

    /**
     * The settings that decide how a run behaves (for example the active model), by name, as text. A flow run records
     * them when it starts and reports a difference when it resumes. Empty when the host has nothing to report.
     */
    default Map<String, String> settings() {
        return Map.of();
    }
}
