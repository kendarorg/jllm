package org.kendar.llm.micrometer;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MicrometerSandboxMetricsTest {

    @Test
    void countsEventsAndReportsContainers() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        var m = new MicrometerSandboxMetrics(registry);
        for (String a : new String[]{"start", "start", "stop", "backup", "remove", "drop", "sweep"}) m.sandboxEvent(a);
        m.sandboxContainers(3);
        assertEquals(2.0, registry.get("jllm.sandbox.events").tag("action", "start").counter().count());
        assertEquals(1.0, registry.get("jllm.sandbox.events").tag("action", "sweep").counter().count());
        assertEquals(1.0, registry.get("jllm.sandbox.events").tag("action", "backup").counter().count());
        assertEquals(3.0, registry.get("jllm.sandbox.containers").gauge().value());
        m.sandboxContainers(1);
        assertEquals(1.0, registry.get("jllm.sandbox.containers").gauge().value());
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
}
