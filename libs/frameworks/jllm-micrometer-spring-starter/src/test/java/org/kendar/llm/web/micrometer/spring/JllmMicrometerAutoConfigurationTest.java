package org.kendar.llm.web.micrometer.spring;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.hooks.Hook;
import org.kendar.llm.harness.hooks.HookContext;
import org.kendar.llm.harness.hooks.HookEvent;
import org.kendar.llm.harness.plugin.HarnessPlugin;
import org.kendar.llm.harness.plugin.PluginRegistrar;
import org.kendar.llm.micrometer.MicrometerPlugin;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.lang.reflect.Proxy;
import java.util.EnumMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class JllmMicrometerAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(JllmMicrometerAutoConfiguration.class));

    private static Map<HookEvent, Hook> install(HarnessPlugin plugin) {
        Map<HookEvent, Hook> hooks = new EnumMap<>(HookEvent.class);
        org.kendar.llm.harness.plugin.ServiceRegistry services = new org.kendar.llm.harness.plugin.ServiceRegistry();
        plugin.install((PluginRegistrar) Proxy.newProxyInstance(
                JllmMicrometerAutoConfigurationTest.class.getClassLoader(),
                new Class<?>[]{PluginRegistrar.class}, (proxy, m, a) -> {
                    if (m.getName().equals("services")) return services;
                    if (m.getName().equals("hook")) hooks.put((HookEvent) a[0], (Hook) a[1]);
                    return proxy;
                }));
        return hooks;
    }

    @Test
    void recordsInTheApplicationsRegistry() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        runner.withBean(MeterRegistry.class, () -> registry).run(ctx -> {
            assertEquals("micrometer", ctx.getBean(HarnessPlugin.class).id());
            install(ctx.getBean(MicrometerPlugin.class)).get(HookEvent.POST_TOOL)
                    .run(HookContext.postTool("c", "shell", null, "o", false, 5));
            assertEquals(1, registry.get("jllm.tool.duration").tags("tool", "shell").timer().count());
        });
    }

    @Test
    void sandboxMetricsInTheApplicationsRegistry() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        runner.withBean(MeterRegistry.class, () -> registry).run(ctx -> {
            var m = ctx.getBean(org.kendar.llm.harness.HarnessMetrics.class);
            m.sandboxEvent("start");
            m.sandboxContainers(Map.of("default", 2));
            assertEquals(1.0, registry.get("jllm.sandbox.events").tag("action", "start").counter().count());
            assertEquals(2.0, registry.get("jllm.sandbox.containers").tag("host", "default").gauge().value());
        });
    }

    @Test
    void ownHarnessMetricsWins() {
        var own = org.kendar.llm.harness.HarnessMetrics.noop();
        runner.withBean("own", org.kendar.llm.harness.HarnessMetrics.class, () -> own)
                .run(ctx -> assertSame(own, ctx.getBean(org.kendar.llm.harness.HarnessMetrics.class)));
    }

    @Test
    void fallsBackToTheGlobalRegistry() {
        SimpleMeterRegistry global = new SimpleMeterRegistry();
        Metrics.addRegistry(global);
        try {
            runner.run(ctx -> {
                install(ctx.getBean(MicrometerPlugin.class)).get(HookEvent.POST_TOOL)
                        .run(HookContext.postTool("c", "global-tool", null, "o", false, 5));
                assertEquals(1, global.get("jllm.tool.duration").tags("tool", "global-tool").timer().count());
            });
        } finally {
            Metrics.removeRegistry(global);
        }
    }

    @Test
    void applicationPluginWins() {
        MicrometerPlugin own = new MicrometerPlugin(new SimpleMeterRegistry());
        runner.withBean("own", MicrometerPlugin.class, () -> own)
                .run(ctx -> assertSame(own, ctx.getBean(MicrometerPlugin.class)));
    }

    @Test
    void disabledByProperty() {
        runner.withPropertyValues("jllm.micrometer.enabled=false")
                .run(ctx -> assertTrue(ctx.getBeansOfType(HarnessPlugin.class).isEmpty()));
    }

    @Test
    void absentWithoutMicrometerClasses() {
        runner.withClassLoader(new FilteredClassLoader(MeterRegistry.class))
                .run(ctx -> assertTrue(ctx.getBeansOfType(HarnessPlugin.class).isEmpty()));
    }
}
