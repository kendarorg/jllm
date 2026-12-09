package org.kendar.llm.harness.workflows;

/**
 * Published by a multi-user host: the global "runs disabled" kill switch, seen by every part that starts a run that is
 * not a chat turn (flows, tasks). Without this service nothing is refused.
 */
@FunctionalInterface
public interface RunStartGate {

    /**
     * @param admin whether the caller is an administrator (never refused)
     * @return the text to tell the user when a run must not start now; null when it may
     */
    String refusal(boolean admin);
}
