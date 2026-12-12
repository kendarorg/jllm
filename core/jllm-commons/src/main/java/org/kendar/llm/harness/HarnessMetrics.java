package org.kendar.llm.harness;

import org.kendar.llm.harness.llm.Usage;

import java.time.Duration;

/**
 * Instrumentation hook of the harness. Metric names are neutral ({@code harness.*}). Model calls, token usage and
 * credential use carry {@code user}: the id of the user the call ran for, or null when it ran for nobody (a startup
 * probe, a host without users). An adapter that tags metrics with it should mind the cardinality.
 */
public interface HarnessMetrics {

    void modelCall(String user, Duration d, String outcome);

    void tokens(String user, Usage u);

    void toolCall(String tool, String outcome, Duration d);

    void turn();

    void compaction(int tier);

    /** A context-strategy step other than compaction tiers, e.g. {@code mask} or {@code segment}. */
    default void context(String kind) {
    }

    void approval(String kind, boolean approved);

    /**
     * A model call of a provider with per-user authentication carried a credential: {@code kind} is {@code user} (the
     * caller's own) or {@code shared} (the shared OAuth credential or the global key). Never the credential itself.
     */
    default void credential(String user, String provider, String kind) {
    }

    /**
     * A sandbox lifecycle event: {@code start}, {@code stop}, {@code backup}, {@code remove}, {@code drop} (a user's data
     * dropped) or {@code sweep} (one idle sweep that did something). Counters only: no user, no chat.
     */
    default void sandboxEvent(String action) {
    }

    /**
     * The sandbox containers this node tracks now per docker host ({@code default}: the process's own host), reported
     * at each lifecycle event. A host whose containers are all gone is reported with 0.
     */
    default void sandboxContainers(java.util.Map<String, Integer> perHost) {
    }

    /**
     * The source of the number of chat runs in progress on this node, given once by the run service. Read at each
     * scrape; on a shared cluster every node reports its own.
     */
    default void activeRuns(java.util.function.IntSupplier running) {
    }

    /**
     * A workspace snapshot was stored for a chat step: {@code reason} {@code step}, {@code run-end} or {@code backup};
     * {@code size} the bytes of the workspace, {@code added} the bytes it added to the store, {@code took} the download
     * and save. No user, no chat.
     */
    default void snapshot(String reason, long size, long added, Duration took) {
    }

    /**
     * A boundary where a chat's workspace had changes no snapshot holds: {@code outcome} {@code taken}, {@code busy} (a
     * command was running: tried again at the next boundary) or {@code failed}; not called for a runner that keeps no
     * snapshots. {@code lag} how long the workspace had been ahead of its last snapshot (from the first unsaved change to now).
     */
    default void snapshotLag(String outcome, Duration lag) {
    }

    /**
     * A node took over the run of a node that died ({@code jllm.cluster=redis}): {@code outcome} is {@code resumed}
     * (the run goes on from its last finished step), {@code restarted} (the user message was not stored yet: the run
     * starts again) or {@code finished} (its answer was stored already: nothing to continue). No user, no chat.
     */
    default void failover(String outcome) {
    }

    static HarnessMetrics noop() {
        return new HarnessMetrics() {
            @Override public void modelCall(String user, Duration d, String outcome) { }
            @Override public void tokens(String user, Usage u) { }
            @Override public void toolCall(String tool, String outcome, Duration d) { }
            @Override public void turn() { }
            @Override public void compaction(int tier) { }
            @Override public void approval(String kind, boolean approved) { }
        };
    }
}
