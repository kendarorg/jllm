package org.kendar.llm.micrometer;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.hooks.Hook;
import org.kendar.llm.harness.hooks.HookContext;
import org.kendar.llm.harness.hooks.HookEvent;
import org.kendar.llm.harness.llm.Usage;
import org.kendar.llm.harness.plugin.HarnessPlugin;
import org.kendar.llm.harness.plugin.PluginRegistrar;

import java.lang.reflect.Proxy;
import java.util.EnumMap;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class MicrometerPluginTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final Map<HookEvent, Hook> hooks = new EnumMap<>(HookEvent.class);

    private final org.kendar.llm.harness.plugin.ServiceRegistry services = new org.kendar.llm.harness.plugin.ServiceRegistry();

    private void install(MicrometerPlugin plugin) {
        PluginRegistrar r = (PluginRegistrar) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{PluginRegistrar.class}, (proxy, m, a) -> {
                    if (m.getName().equals("hook")) hooks.put((HookEvent) a[0], (Hook) a[1]);
                    if (m.getName().equals("services")) return services;
                    return proxy;
                });
        plugin.install(r);
    }

    private void fire(HookContext c) throws Exception {
        hooks.get(c.event()).run(c);
    }

    @Test
    void recordsTimersAndCounters() throws Exception {
        install(new MicrometerPlugin(registry));
        fire(HookContext.afterLlm("c", "main", "t", false, 250, new Usage(100, 20, 5, 0, 0, 0, 0, 0)));
        fire(HookContext.afterLlm("c", "main", "", true, 10, null));
        fire(HookContext.postTool("c", "shell", null, "o", false, 40));
        fire(HookContext.postTool("c", "shell", null, "o", true, 60));
        fire(HookContext.after(HookEvent.POST_AGENT, "c", "main", "a", true));

        var llmOk = registry.get("jllm.llm.duration").tags("agent", "main", "outcome", "ok").timer();
        assertEquals(1, llmOk.count());
        assertEquals(250.0, llmOk.totalTime(TimeUnit.MILLISECONDS), 0.5);
        assertEquals(1, registry.get("jllm.llm.duration").tags("outcome", "error").timer().count());
        assertEquals(100.0, registry.get("jllm.llm.tokens").tags("type", "input").counter().count());
        assertEquals(20.0, registry.get("jllm.llm.tokens").tags("type", "output").counter().count());
        assertEquals(5.0, registry.get("jllm.llm.tokens").tags("type", "cache_read").counter().count());
        assertNull(registry.find("jllm.llm.tokens").tags("type", "cache_creation").counter());
        assertEquals(1.0, registry.get("jllm.llm.errors").counter().count());
        assertEquals(2, registry.get("jllm.tool.duration").tags("tool", "shell").timers().stream()
                .mapToLong(t -> t.count()).sum());
        assertEquals(1.0, registry.get("jllm.tool.errors").tags("tool", "shell").counter().count());
        assertEquals(1.0, registry.get("jllm.agent.runs").tags("outcome", "error").counter().count());
        assertEquals(1.0, registry.get("jllm.agent.errors").counter().count());
    }

    @Test
    void recordsReasoningTokensCostAndUnpricedCalls() throws Exception {
        install(new MicrometerPlugin(registry));
        fire(HookContext.afterLlm("c", "main", "t", false, 1, new Usage(10, 20, 0, 0, 8, 0, 0.5, 0)));
        fire(HookContext.afterLlm("c", "main", "t", false, 1, new Usage(10, 20, 0, 0, 0, 0, 0.25, 0)));
        fire(HookContext.afterLlm("c", "main", "t", false, 1, new Usage(10, 20, 0, 0, 0, 0, 0, 1)));
        assertEquals(8.0, registry.get("jllm.llm.tokens").tags("type", "reasoning").counter().count());
        assertEquals(0.75, registry.get("jllm.llm.cost").tags("agent", "main").counter().count(), 1e-12);
        assertEquals(1.0, registry.get("jllm.llm.unpriced").tags("agent", "main").counter().count());
    }

    @Test
    void countsLimitHitsAuditEventsAndAuditFailures() throws Exception {
        install(new MicrometerPlugin(registry));
        var n = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance;
        fire(HookContext.audit(n.objectNode().put("action", "limit.hit").put("detail", "runsPerHour (limit 20)"), "x"));
        fire(HookContext.audit(n.objectNode().put("action", "limit.hit").put("detail", "chats (limit 5)"), "x"));
        fire(HookContext.audit(n.objectNode().put("action", "sandbox.create.failed"), "x"));
        assertEquals(1.0, registry.get("jllm.limit.hits").tags("limit", "runsPerHour").counter().count());
        assertEquals(1.0, registry.get("jllm.limit.hits").tags("limit", "chats").counter().count());
        assertEquals(2.0, registry.get("jllm.audit.events").tags("action", "limit.hit").counter().count());
        assertEquals(1.0, registry.get("jllm.audit.events").tags("action", "sandbox.create.failed").counter().count());

        assertEquals(0.0, registry.get("jllm.audit.failures").functionCounter().count());
        long[] failed = {0};
        services.publish(org.kendar.llm.harness.audit.AuditStore.class, (org.kendar.llm.harness.audit.AuditStore)
                Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{org.kendar.llm.harness.audit.AuditStore.class},
                        (p, m, a) -> m.getName().equals("failures") ? (Object) failed[0] : null));
        failed[0] = 3;
        assertEquals(3.0, registry.get("jllm.audit.failures").functionCounter().count());
    }

    @Test
    void countsClusterErrorsAndFailOpenOfThePublishedCluster() {
        install(new MicrometerPlugin(registry));
        assertEquals(0.0, registry.get("jllm.cluster.errors").functionCounter().count());
        assertEquals(0.0, registry.get("jllm.cluster.fail.open").functionCounter().count());
        long[] errors = {0};
        var memory = org.kendar.llm.cluster.Cluster.memory();
        var cluster = new org.kendar.llm.cluster.Cluster("n", "test", memory.expiring(), memory.counters(),
                memory.locks(), memory.events(), memory.signals(), null, () -> errors[0], null);
        services.publish(org.kendar.llm.cluster.Cluster.class, cluster);
        errors[0] = 4;
        cluster.failOpen("rate limit", new org.kendar.llm.cluster.ClusterUnavailableException("down", null));
        assertEquals(4.0, registry.get("jllm.cluster.errors").functionCounter().count());
        assertEquals(1.0, registry.get("jllm.cluster.fail.open").functionCounter().count());
    }

    @Test
    void gaugesTheSiemForwardingLag() throws Exception {
        install(new MicrometerPlugin(registry));
        assertEquals(0.0, registry.get("jllm.audit.forward.pending").gauge().value());
        long now = System.currentTimeMillis();
        var cursors = java.util.List.of(
                new org.kendar.llm.harness.audit.SequencedAuditStore.Cursor("a", 95, java.time.Instant.ofEpochMilli(now - 1_000)),
                new org.kendar.llm.harness.audit.SequencedAuditStore.Cursor("b", 60, java.time.Instant.ofEpochMilli(now - 120_000)),
                new org.kendar.llm.harness.audit.SequencedAuditStore.Cursor("c", 100, java.time.Instant.ofEpochMilli(now - 900_000)));
        services.publish(org.kendar.llm.harness.audit.AuditStore.class, (org.kendar.llm.harness.audit.AuditStore)
                Proxy.newProxyInstance(getClass().getClassLoader(),
                        new Class<?>[]{org.kendar.llm.harness.audit.SequencedAuditStore.class},
                        (p, m, a) -> switch (m.getName()) {
                            case "lastSeq" -> 100L;
                            case "cursors" -> cursors;
                            default -> null;
                        }));
        assertEquals(40.0, registry.get("jllm.audit.forward.pending").gauge().value());
        double age = registry.get("jllm.audit.forward.age").gauge().value();
        assertTrue(age >= 120 && age < 200, "the oldest cursor with pending records, not the idle one: " + age);
    }

    @Test
    void defaultsToTheGlobalRegistry() throws Exception {
        install(new MicrometerPlugin());
        fire(HookContext.postTool("c", "shell", null, "o", false, 1));
    }

    @Test
    void discoverableByServiceLoader() {
        assertTrue(ServiceLoader.load(HarnessPlugin.class).stream().anyMatch(p -> p.type() == MicrometerPlugin.class));
    }

    @Test
    void describesItselfWithoutSettings() {
        var d = new MicrometerPlugin().describe();
        assertFalse(d.description().isBlank());
        assertTrue(d.fields().isEmpty());
    }
}
