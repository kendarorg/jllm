package org.kendar.llm.otel;

import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.hooks.Hook;
import org.kendar.llm.harness.hooks.HookContext;
import org.kendar.llm.harness.hooks.HookEvent;
import org.kendar.llm.harness.llm.Usage;
import org.kendar.llm.harness.plugin.HarnessPlugin;
import org.kendar.llm.harness.plugin.PluginRegistrar;

import java.lang.reflect.Proxy;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;

import static org.junit.jupiter.api.Assertions.*;

class OtelPluginTest {

    private final InMemorySpanExporter exporter = InMemorySpanExporter.create();
    private OpenTelemetrySdk sdk;
    private final Map<HookEvent, Hook> hooks = new EnumMap<>(HookEvent.class);

    @BeforeEach
    void setUp() {
        sdk = OpenTelemetrySdk.builder().setTracerProvider(
                SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()).build();
        PluginRegistrar r = (PluginRegistrar) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{PluginRegistrar.class}, (proxy, m, a) -> {
                    if (m.getName().equals("hook")) hooks.put((HookEvent) a[0], (Hook) a[1]);
                    return proxy;
                });
        new OtelPlugin(sdk).install(r);
    }

    @AfterEach
    void tearDown() {
        sdk.close();
    }

    private void fire(HookContext c) throws Exception {
        hooks.get(c.event()).run(c);
    }

    private SpanData span(String name) {
        return exporter.getFinishedSpanItems().stream().filter(s -> s.getName().equals(name)).findFirst().orElseThrow();
    }

    @Test
    void spansNestByAgentRun() throws Exception {
        fire(HookContext.before(HookEvent.PRE_AGENT, "c1", HookContext.MAIN, "p"));
        fire(HookContext.afterLlm("c1", HookContext.MAIN, "t", false, 200, new Usage(100, 20, 5, 3, 8, 0, 0.125, 0)));
        fire(HookContext.before(HookEvent.PRE_AGENT, "c1", "explore", "p"));
        fire(HookContext.postTool("c1", "read_file", null, "o", true, 50));
        fire(HookContext.after(HookEvent.POST_AGENT, "c1", "explore", "x", false));
        fire(HookContext.after(HookEvent.POST_AGENT, "c1", HookContext.MAIN, "done", false));

        assertEquals(4, exporter.getFinishedSpanItems().size());
        SpanData main = span("invoke_agent main");
        SpanData sub = span("invoke_agent explore");
        SpanData llm = span("chat");
        SpanData tool = span("execute_tool read_file");
        assertFalse(main.getParentSpanContext().isValid());
        assertEquals(main.getSpanId(), sub.getParentSpanId());
        assertEquals(main.getSpanId(), llm.getParentSpanId());
        assertEquals(sub.getSpanId(), tool.getParentSpanId());
        assertEquals(main.getTraceId(), tool.getTraceId());
        assertEquals(100L, llm.getAttributes().get(OtelPlugin.INPUT_TOKENS));
        assertEquals(20L, llm.getAttributes().get(OtelPlugin.OUTPUT_TOKENS));
        assertEquals(8L, llm.getAttributes().get(OtelPlugin.REASONING));
        assertEquals(0.125, llm.getAttributes().get(OtelPlugin.COST_USD), 1e-12);
        assertNull(llm.getAttributes().get(OtelPlugin.UNPRICED));
        assertEquals("c1", llm.getAttributes().get(OtelPlugin.CHAT_ID));
        assertEquals("read_file", tool.getAttributes().get(OtelPlugin.TOOL_NAME));
        assertEquals(StatusCode.ERROR, tool.getStatus().getStatusCode());
        assertEquals(StatusCode.UNSET, llm.getStatus().getStatusCode());
        // back-dated by the duration
        assertTrue(llm.getEndEpochNanos() - llm.getStartEpochNanos() >= 190_000_000L);
    }

    @Test
    void failedAgentAndCall() throws Exception {
        fire(HookContext.before(HookEvent.PRE_AGENT, "c", HookContext.MAIN, "p"));
        fire(HookContext.afterLlm("c", HookContext.MAIN, "", true, 5, null));
        fire(HookContext.after(HookEvent.POST_AGENT, "c", HookContext.MAIN, "boom", true));
        assertEquals(StatusCode.ERROR, span("chat").getStatus().getStatusCode());
        assertEquals(StatusCode.ERROR, span("invoke_agent main").getStatus().getStatusCode());
    }

    @Test
    void toolOutsideAnAgentIsARoot() throws Exception {
        fire(HookContext.postTool("c", "shell", null, "o", false, 0));
        assertFalse(span("execute_tool shell").getParentSpanContext().isValid());
    }

    @Test
    void newRunClosesStaleAgents() throws Exception {
        fire(HookContext.before(HookEvent.PRE_AGENT, "c", HookContext.MAIN, "p"));
        fire(HookContext.before(HookEvent.PRE_AGENT, "c", HookContext.MAIN, "p"));
        assertEquals(1, exporter.getFinishedSpanItems().size());
    }

    @Test
    void worksWithGlobalNoop() throws Exception {
        PluginRegistrar r = (PluginRegistrar) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{PluginRegistrar.class}, (proxy, m, a) -> {
                    if (m.getName().equals("hook")) hooks.put((HookEvent) a[0], (Hook) a[1]);
                    return proxy;
                });
        new OtelPlugin().install(r); // GlobalOpenTelemetry without SDK: no-op spans
        fire(HookContext.postTool("c", "shell", null, "o", false, 1));
    }

    @Test
    void discoverableByServiceLoader() {
        assertTrue(ServiceLoader.load(HarnessPlugin.class).stream().anyMatch(p -> p.type() == OtelPlugin.class));
        assertEquals(List.of("otel"), List.of(new OtelPlugin().id()));
    }

    @Test
    void describesItselfWithoutSettings() {
        var d = new OtelPlugin().describe();
        assertFalse(d.description().isBlank());
        assertTrue(d.fields().isEmpty());
    }
}
