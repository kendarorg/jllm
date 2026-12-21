package org.kendar.llm.micrometer;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MicrometerSandboxMetricsTest {

    @Test
    void countsEventsAndReportsContainersPerHost() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        var m = new MicrometerSandboxMetrics(registry);
        for (String a : new String[]{"start", "start", "stop", "backup", "remove", "drop", "sweep"}) m.sandboxEvent(a);
        m.sandboxContainers(Map.of("default", 3, "h2", 1));
        assertEquals(2.0, registry.get("jllm.sandbox.events").tag("action", "start").counter().count());
        assertEquals(1.0, registry.get("jllm.sandbox.events").tag("action", "sweep").counter().count());
        assertEquals(1.0, registry.get("jllm.sandbox.events").tag("action", "backup").counter().count());
        assertEquals(3.0, registry.get("jllm.sandbox.containers").tag("host", "default").gauge().value());
        assertEquals(1.0, registry.get("jllm.sandbox.containers").tag("host", "h2").gauge().value());
        m.sandboxContainers(Map.of("default", 1, "h2", 0));
        assertEquals(1.0, registry.get("jllm.sandbox.containers").tag("host", "default").gauge().value());
        assertEquals(0.0, registry.get("jllm.sandbox.containers").tag("host", "h2").gauge().value());
    }

    @Test
    void countsFailoversByOutcome() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        var m = new MicrometerSandboxMetrics(registry);
        m.failover("resumed");
        m.failover("resumed");
        m.failover("restarted");
        assertEquals(2.0, registry.get("jllm.runs.failovers").tag("outcome", "resumed").counter().count());
        assertEquals(1.0, registry.get("jllm.runs.failovers").tag("outcome", "restarted").counter().count());
    }

    @Test
    void readsTheActiveRunsOfTheNodeAtEachScrape() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        var m = new MicrometerSandboxMetrics(registry);
        assertEquals(0.0, registry.get("jllm.runs.active").gauge().value());
        AtomicInteger running = new AtomicInteger(2);
        m.activeRuns(running::get);
        assertEquals(2.0, registry.get("jllm.runs.active").gauge().value());
        running.set(0);
        assertEquals(0.0, registry.get("jllm.runs.active").gauge().value());
    }

    @Test
    void recordsSnapshotSizeDurationAndLag() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        var m = new MicrometerSandboxMetrics(registry);
        m.snapshot("step", 1000, 200, Duration.ofMillis(30));
        m.snapshot("step", 3000, 0, Duration.ofMillis(10));
        m.snapshot("run-end", 500, 500, Duration.ofMillis(5));
        m.snapshotLag("taken", Duration.ofSeconds(4));
        m.snapshotLag("busy", Duration.ofSeconds(1));
        var size = registry.get("jllm.snapshot.size").tag("reason", "step").summary();
        assertEquals(2, size.count());
        assertEquals(4000.0, size.totalAmount());
        assertEquals(200.0, registry.get("jllm.snapshot.added").tag("reason", "step").summary().totalAmount());
        assertEquals(1, registry.get("jllm.snapshot.size").tag("reason", "run-end").summary().count());
        assertEquals(40.0, registry.get("jllm.snapshot.duration").tag("reason", "step").timer()
                .totalTime(java.util.concurrent.TimeUnit.MILLISECONDS));
        assertEquals(4.0, registry.get("jllm.snapshot.lag").tag("outcome", "taken").timer()
                .totalTime(java.util.concurrent.TimeUnit.SECONDS));
        assertEquals(1, registry.get("jllm.snapshot.lag").tag("outcome", "busy").timer().count());
    }
}
