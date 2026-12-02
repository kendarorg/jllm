package org.kendar.llm.harness.sandbox;

/**
 * A sandbox lifecycle event, for the audit trail and the metrics.
 *
 * @param action     {@code start}, {@code stop}, {@code backup}, {@code remove}, {@code drop} (a user's data) or
 *                   {@code sweep} (one idle sweep that did something)
 * @param container  the container name, or the user id for {@code drop}; null for a sweep
 * @param user       the owner user, null when unknown (CLI)
 * @param detail     short text of the outcome
 * @param containers how many containers the runner tracks after the event
 */
public record SandboxEvent(String action, String container, String user, String detail, int containers) {
}
