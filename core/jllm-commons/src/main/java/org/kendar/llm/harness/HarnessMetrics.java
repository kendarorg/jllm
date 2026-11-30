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
