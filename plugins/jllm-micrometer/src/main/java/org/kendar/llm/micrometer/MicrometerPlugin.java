package org.kendar.llm.micrometer;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Metrics;
import org.kendar.llm.harness.hooks.HookContext;
import org.kendar.llm.harness.hooks.HookEvent;
import org.kendar.llm.harness.hooks.HookResult;
import org.kendar.llm.harness.llm.Usage;
import org.kendar.llm.harness.plugin.HarnessPlugin;
import org.kendar.llm.harness.plugin.PluginRegistrar;

import java.time.Duration;

/**
 * Micrometer metrics from the hooks.
 * <ul>
 *   <li>{@code jllm.llm.duration} timer, tags {@code agent}, {@code outcome} ({@code ok}/{@code error})</li>
 *   <li>{@code jllm.tool.duration} timer, tags {@code tool}, {@code outcome}</li>
 *   <li>{@code jllm.llm.tokens} counter, tags {@code agent}, {@code type} ({@code input}, {@code output},
 *       {@code cache_read}, {@code cache_creation})</li>
 *   <li>{@code jllm.llm.errors}, {@code jllm.tool.errors}, {@code jllm.agent.errors} counters</li>
 *   <li>{@code jllm.agent.runs} counter, tags {@code agent}, {@code outcome}</li>
 * </ul>
 * Without an argument the plugin records into {@link Metrics#globalRegistry}.
 */
public final class MicrometerPlugin implements HarnessPlugin {

    private final MeterRegistry registry;

    /** Records into {@link Metrics#globalRegistry}. */
    public MicrometerPlugin() {
        this(Metrics.globalRegistry);
    }

    public MicrometerPlugin(MeterRegistry registry) {
        this.registry = java.util.Objects.requireNonNull(registry, "registry");
    }

    @Override
    public String id() {
        return "micrometer";
    }

    @Override
    public void install(PluginRegistrar r) {
        r.hook(HookEvent.POST_LLM, c -> {
            llm(c);
            return HookResult.allow();
        });
        r.hook(HookEvent.POST_TOOL, c -> {
            tool(c);
            return HookResult.allow();
        });
        r.hook(HookEvent.POST_AGENT, c -> {
            agent(c);
            return HookResult.allow();
        });
    }

    private static String outcome(boolean error) {
        return error ? "error" : "ok";
    }

    private static String agentOf(HookContext c) {
        return c.agent() == null ? HookContext.MAIN : c.agent();
    }

    private void llm(HookContext c) {
        String agent = agentOf(c);
        registry.timer("jllm.llm.duration", "agent", agent, "outcome", outcome(c.isError()))
                .record(Duration.ofMillis(Math.max(0, c.durationMs())));
        if (c.isError()) registry.counter("jllm.llm.errors", "agent", agent).increment();
        Usage u = c.usage();
        if (u != null) {
            tokens(agent, "input", u.inputTokens());
            tokens(agent, "output", u.outputTokens());
            tokens(agent, "cache_read", u.cacheReadTokens());
            tokens(agent, "cache_creation", u.cacheCreationTokens());
        }
    }

    private void tokens(String agent, String type, long n) {
        if (n > 0) registry.counter("jllm.llm.tokens", "agent", agent, "type", type).increment(n);
    }

    private void tool(HookContext c) {
        String tool = String.valueOf(c.tool());
        registry.timer("jllm.tool.duration", "tool", tool, "outcome", outcome(c.isError()))
                .record(Duration.ofMillis(Math.max(0, c.durationMs())));
        if (c.isError()) registry.counter("jllm.tool.errors", "tool", tool).increment();
    }

    private void agent(HookContext c) {
        String agent = agentOf(c);
        registry.counter("jllm.agent.runs", "agent", agent, "outcome", outcome(c.isError())).increment();
        if (c.isError()) registry.counter("jllm.agent.errors", "agent", agent).increment();
    }
}
