package org.kendar.llm.harness.sandbox;

/** What {@link Lifecycle#snapshot} did. */
public enum SnapshotOutcome {
    /** A snapshot of the workspace was stored and linked to the step. */
    TAKEN,
    /** A command was running in the container: nothing was taken, try again at the next step. */
    BUSY,
    /** Nothing to take: the runner keeps no snapshots, there is no container, or per-step snapshots are off. */
    NONE,
    /** Taking it failed (reported as a warning); the run goes on. */
    FAILED
}
