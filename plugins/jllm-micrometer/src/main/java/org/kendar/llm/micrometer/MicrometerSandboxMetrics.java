package org.kendar.llm.micrometer;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Metrics;
import org.kendar.llm.harness.HarnessMetrics;
import org.kendar.llm.harness.llm.Usage;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The sandbox and failover part of {@link HarnessMetrics} in Micrometer; every other callback is a no-op (model calls, tool calls
 * and agent runs are the {@link MicrometerPlugin}'s).
 * <ul>
 *   <li>{@code jllm.sandbox.events} counter, tag {@code action} ({@code start}, {@code stop}, {@code backup},
 *       {@code remove}, {@code drop}, {@code sweep})</li>
 *   <li>{@code jllm.sandbox.containers} gauge: the containers the server tracks, as of the last event</li>
 *   <li>{@code jllm.runs.failovers} counter, tag {@code outcome} ({@code resumed}, {@code restarted},
 *       {@code finished}): runs this node took over from a node that died</li>
 * </ul>
 * Without an argument it records into {@link Metrics#globalRegistry}.
 */
public final class MicrometerSandboxMetrics implements HarnessMetrics {

    private final MeterRegistry registry;
    private final AtomicInteger containers = new AtomicInteger();

    public MicrometerSandboxMetrics() {
        this(Metrics.globalRegistry);
    }

    public MicrometerSandboxMetrics(MeterRegistry registry) {
        this.registry = Objects.requireNonNull(registry, "registry");
        Gauge.builder("jllm.sandbox.containers", containers, AtomicInteger::get).register(registry);
    }

    @Override
    public void sandboxEvent(String action) {
        registry.counter("jllm.sandbox.events", "action", action == null ? "unknown" : action).increment();
    }

    @Override
    public void sandboxContainers(int count) {
        containers.set(count);
    }

    @Override
    public void failover(String outcome) {
        registry.counter("jllm.runs.failovers", "outcome", outcome == null ? "unknown" : outcome).increment();
    }

    @Override public void modelCall(String user, Duration d, String outcome) { }
    @Override public void tokens(String user, Usage u) { }
    @Override public void toolCall(String tool, String outcome, Duration d) { }
    @Override public void turn() { }
    @Override public void compaction(int tier) { }
    @Override public void approval(String kind, boolean approved) { }
}
