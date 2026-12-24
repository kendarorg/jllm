package org.kendar.llm.harness.sandbox;

import java.util.Map;

/**
 * A sandbox lifecycle event, for the audit trail and the metrics.
 *
 * @param action            {@code start}, {@code stop}, {@code backup}, {@code remove}, {@code drop} (a user's data) or
 *                          {@code sweep} (one idle sweep that did something)
 * @param container         the container name, or the user id for {@code drop}; null for a sweep
 * @param user              the owner user, null when unknown (CLI)
 * @param detail            short text of the outcome
 * @param containersPerHost how many containers the runner tracks after the event, per docker host ({@code default}:
 *                          the process's own); every host the runner tracked a container on is listed, 0 when none is left
 */
public record SandboxEvent(String action, String container, String user, String detail,
                           Map<String, Integer> containersPerHost) {

    public SandboxEvent {
        containersPerHost = Map.copyOf(containersPerHost);
    }

    /** How many containers the runner tracks after the event, on every host. */
    public int containers() {
        return containersPerHost.values().stream().mapToInt(Integer::intValue).sum();
    }
}
