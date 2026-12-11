package org.kendar.llm.micrometer;

import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Metrics;
import org.kendar.llm.harness.HarnessMetrics;
import org.kendar.llm.harness.llm.Usage;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntSupplier;

/**
 * The sandbox, run, snapshot and failover part of {@link HarnessMetrics} in Micrometer; every other callback is a no-op
 * (model calls, tool calls and agent runs are the {@link MicrometerPlugin}'s). Every node exports its own values: the
 * scrape target (or a common tag the operator adds) tells the nodes apart.
 * <ul>
 *   <li>{@code jllm.sandbox.events} counter, tag {@code action} ({@code start}, {@code stop}, {@code backup},
 *       {@code remove}, {@code drop}, {@code sweep})</li>
 *   <li>{@code jllm.sandbox.containers} gauge, tag {@code host} (the docker host, {@code default} for the process's
 *       own): the containers this node tracks there, as of the last event</li>
 *   <li>{@code jllm.runs.active} gauge: chat runs in progress on this node</li>
 *   <li>{@code jllm.runs.failovers} counter, tag {@code outcome} ({@code resumed}, {@code restarted},
 *       {@code finished}): runs this node took over from a node that died</li>
 *   <li>{@code jllm.snapshot.size} and {@code jllm.snapshot.added} summaries in bytes, tag {@code reason}
 *       ({@code step}, {@code run-end}, {@code backup}): the workspace and what it added to the store;
 *       {@code jllm.snapshot.duration} timer, tag {@code reason}: download and save</li>
 *   <li>{@code jllm.snapshot.lag} timer, tag {@code outcome} ({@code taken}, {@code busy}, {@code failed}): at each
 *       snapshot attempt, how long the workspace had been ahead of its last snapshot</li>
 * </ul>
 * Without an argument it records into {@link Metrics#globalRegistry}.
 */
public final class MicrometerSandboxMetrics implements HarnessMetrics {

    private final MeterRegistry registry;
    private final Map<String, AtomicInteger> containers = new ConcurrentHashMap<>();
    private final AtomicReference<IntSupplier> running = new AtomicReference<>(() -> 0);

    public MicrometerSandboxMetrics() {
        this(Metrics.globalRegistry);
    }

    public MicrometerSandboxMetrics(MeterRegistry registry) {
        this.registry = Objects.requireNonNull(registry, "registry");
        Gauge.builder("jllm.runs.active", running, r -> r.get().getAsInt())
                .description("Chat runs in progress on this node").register(registry);
    }

    @Override
    public void sandboxEvent(String action) {
        registry.counter("jllm.sandbox.events", "action", action == null ? "unknown" : action).increment();
    }

    @Override
    public void sandboxContainers(Map<String, Integer> perHost) {
        if (perHost == null) return;
        perHost.forEach((host, n) -> containers.computeIfAbsent(host, h -> {
            AtomicInteger v = new AtomicInteger();
            Gauge.builder("jllm.sandbox.containers", v, AtomicInteger::get).tag("host", h)
                    .description("Sandbox containers this node tracks on the docker host").register(registry);
            return v;
        }).set(n == null ? 0 : n));
    }

    @Override
    public void activeRuns(IntSupplier source) {
        running.set(source == null ? () -> 0 : source);
    }

    @Override
    public void snapshot(String reason, long size, long added, Duration took) {
        String r = reason == null ? "unknown" : reason;
        DistributionSummary.builder("jllm.snapshot.size").baseUnit("bytes").tag("reason", r)
                .description("Bytes of the workspace of a stored snapshot").register(registry).record(Math.max(0, size));
        DistributionSummary.builder("jllm.snapshot.added").baseUnit("bytes").tag("reason", r)
                .description("Bytes a snapshot added to the store").register(registry).record(Math.max(0, added));
        registry.timer("jllm.snapshot.duration", "reason", r).record(took == null ? Duration.ZERO : took);
    }

    @Override
    public void snapshotLag(String outcome, Duration lag) {
        registry.timer("jllm.snapshot.lag", "outcome", outcome == null ? "unknown" : outcome)
                .record(lag == null ? Duration.ZERO : lag);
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
