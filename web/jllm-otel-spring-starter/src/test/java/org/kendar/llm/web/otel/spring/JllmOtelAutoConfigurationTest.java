package org.kendar.llm.web.otel.spring;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.hooks.Hook;
import org.kendar.llm.harness.hooks.HookContext;
import org.kendar.llm.harness.hooks.HookEvent;
import org.kendar.llm.harness.plugin.HarnessPlugin;
import org.kendar.llm.harness.plugin.PluginRegistrar;
import org.kendar.llm.otel.OtelPlugin;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.lang.reflect.Proxy;
import java.util.EnumMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class JllmOtelAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(JllmOtelAutoConfiguration.class));

    private static Map<HookEvent, Hook> install(HarnessPlugin plugin) {
        Map<HookEvent, Hook> hooks = new EnumMap<>(HookEvent.class);
        plugin.install((PluginRegistrar) Proxy.newProxyInstance(JllmOtelAutoConfigurationTest.class.getClassLoader(),
                new Class<?>[]{PluginRegistrar.class}, (proxy, m, a) -> {
                    if (m.getName().equals("hook")) hooks.put((HookEvent) a[0], (Hook) a[1]);
                    return proxy;
                }));
        return hooks;
    }

    @Test
    void pluginIsABeanOfTypeHarnessPlugin() {
        runner.run(ctx -> {
            assertEquals(1, ctx.getBeansOfType(HarnessPlugin.class).size());
            assertEquals("otel", ctx.getBean(HarnessPlugin.class).id());
        });
    }

    @Test
    void usesTheApplicationsOpenTelemetryBean() {
        InMemorySpanExporter exporter = InMemorySpanExporter.create();
        OpenTelemetry sdk = OpenTelemetrySdk.builder().setTracerProvider(
                SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()).build();
        runner.withBean(OpenTelemetry.class, () -> sdk).run(ctx -> {
            var hooks = install(ctx.getBean(OtelPlugin.class));
            hooks.get(HookEvent.POST_TOOL).run(HookContext.postTool("c", "shell", null, "o", false, 5));
            assertEquals(1, exporter.getFinishedSpanItems().size());
            assertEquals("execute_tool shell", exporter.getFinishedSpanItems().get(0).getName());
        });
    }

    @Test
    void fallsBackToTheGlobalInstance() {
        runner.run(ctx -> {
            var hooks = install(ctx.getBean(OtelPlugin.class));
            hooks.get(HookEvent.POST_TOOL).run(HookContext.postTool("c", "shell", null, "o", false, 5)); // no-op, no failure
        });
    }

    @Test
    void applicationPluginWins() {
        OtelPlugin own = new OtelPlugin(OpenTelemetry.noop());
        runner.withBean("own", OtelPlugin.class, () -> own).run(ctx -> assertSame(own, ctx.getBean(OtelPlugin.class)));
    }

    @Test
    void disabledByProperty() {
        runner.withPropertyValues("jllm.otel.enabled=false")
                .run(ctx -> assertTrue(ctx.getBeansOfType(HarnessPlugin.class).isEmpty()));
    }

    @Test
    void absentWithoutOpenTelemetryClasses() {
        runner.withClassLoader(new FilteredClassLoader(OpenTelemetry.class))
                .run(ctx -> assertTrue(ctx.getBeansOfType(HarnessPlugin.class).isEmpty()));
    }
}
