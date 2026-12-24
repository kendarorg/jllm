package org.kendar.llm.micrometer;

import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Metrics;
import org.kendar.llm.cluster.Cluster;
import org.kendar.llm.harness.audit.AuditStore;
import org.kendar.llm.harness.audit.SequencedAuditStore;
import org.kendar.llm.harness.hooks.HookContext;
import org.kendar.llm.harness.hooks.HookEvent;
import org.kendar.llm.harness.hooks.HookResult;
import org.kendar.llm.harness.llm.Usage;
import org.kendar.llm.harness.plugin.HarnessPlugin;
import org.kendar.llm.harness.plugin.PluginDescriptor;
import org.kendar.llm.harness.plugin.PluginRegistrar;

import java.time.Duration;

/**
 * Micrometer metrics from the hooks.
 * <ul>
 *   <li>{@code jllm.llm.duration} timer, tags {@code agent}, {@code outcome} ({@code ok}/{@code error})</li>
 *   <li>{@code jllm.tool.duration} timer, tags {@code tool}, {@code outcome}</li>
 *   <li>{@code jllm.llm.tokens} counter, tags {@code agent}, {@code type} ({@code input}, {@code output},
 *       {@code cache_read}, {@code cache_creation}, {@code reasoning}: the part of the output spent on reasoning)</li>
 *   <li>{@code jllm.llm.cost} counter in USD, tag {@code agent}: the estimated cost of the priced calls (a
 *       provider without pricing adds nothing); {@code jllm.llm.unpriced} counts the calls that used tokens but had
 *       no price</li>
 *   <li>{@code jllm.llm.errors}, {@code jllm.tool.errors}, {@code jllm.agent.errors} counters</li>
 *   <li>{@code jllm.agent.runs} counter, tags {@code agent}, {@code outcome}</li>
 *   <li>{@code jllm.limit.hits} counter, tag {@code limit} (the key of the role limit, for example
 *       {@code runsPerHour}): every {@code limit.hit} audit event, so once per user, key and window, not per request</li>
 *   <li>{@code jllm.audit.events} counter, tag {@code action}: every audit event raised on the harness (including
 *       {@code sandbox.create.failed} and {@code budget.blocked})</li>
 *   <li>{@code jllm.audit.failures} counter: records the audit store failed to write since the process started
 *       (present when the audit plugin is installed)</li>
 *   <li>{@code jllm.cluster.errors} counter: calls of this node that did not reach the cluster backend (Redis), and
 *       {@code jllm.cluster.fail.open} counter: checks let through meanwhile (rate limits); 0 on {@code memory}</li>
 *   <li>{@code jllm.audit.forward.pending} gauge: records not yet delivered by the most behind SIEM sink, and
 *       {@code jllm.audit.forward.age} gauge (seconds): how long that sink's cursor has not moved while records are
 *       pending (both 0 without SIEM forwarding or on a store without delivery cursors)</li>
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
    public PluginDescriptor describe() {
        return PluginDescriptor.of("Publishes Micrometer metrics: model and tool calls, tokens, cost, errors, "
                + "limits and the audit trail.");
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
        r.hook(HookEvent.AUDIT, c -> {
            audit(c);
            return HookResult.allow();
        });
        // the audit plugin publishes its store; looked up at each scrape, so the install order does not matter
        var services = r.services();
        FunctionCounter.builder("jllm.audit.failures", services,
                        s -> s.lookup(AuditStore.class).map(AuditStore::failures).orElse(0L))
                .description("Audit records the store failed to write").register(registry);
        // the cluster the host published (jllm.cluster): 0 on the single-node memory backend
        FunctionCounter.builder("jllm.cluster.errors", services,
                        s -> s.lookup(Cluster.class).map(Cluster::errorCount).orElse(0L))
                .description("Calls of this node that did not reach the cluster backend").register(registry);
        FunctionCounter.builder("jllm.cluster.fail.open", services,
                        s -> s.lookup(Cluster.class).map(Cluster::failOpenCount).orElse(0L))
                .description("Checks let through because the cluster backend was down").register(registry);
        Gauge.builder("jllm.audit.forward.pending", services, s -> forwardLag(s, false))
                .description("Audit records not yet delivered to a SIEM sink (the most behind sink)").register(registry);
        Gauge.builder("jllm.audit.forward.age", services, s -> forwardLag(s, true)).baseUnit("seconds")
                .description("How long the most behind SIEM sink has not delivered while records are pending")
                .register(registry);
    }

    /** The worst sink: its pending records, or how long (seconds) its cursor has not moved while records are pending. */
    private static double forwardLag(org.kendar.llm.harness.plugin.ServiceRegistry services, boolean age) {
        if (!(services.lookup(AuditStore.class).orElse(null) instanceof SequencedAuditStore store)) return 0;
        long last = store.lastSeq();
        long now = System.currentTimeMillis();
        double worst = 0;
        for (SequencedAuditStore.Cursor c : store.cursors()) {
            long pending = Math.max(0, last - c.seq());
            if (pending == 0) continue;
            double v = age ? Math.max(0, now - c.updatedAt().toEpochMilli()) / 1000.0 : pending;
            worst = Math.max(worst, v);
        }
        return worst;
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
            tokens(agent, "reasoning", u.reasoningTokens());
            if (u.costUsd() > 0) {
                registry.counter("jllm.llm.cost", "agent", agent).increment(u.costUsd());
            }
            if (u.unpricedTurns() > 0) {
                registry.counter("jllm.llm.unpriced", "agent", agent).increment(u.unpricedTurns());
            }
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

    private void audit(HookContext c) {
        var in = c.input();
        String action = in == null || !in.hasNonNull("action") ? "unknown" : in.get("action").asText();
        registry.counter("jllm.audit.events", "action", action).increment();
        if (in != null && "limit.hit".equals(action)) {
            String detail = in.path("detail").asText("");
            int sp = detail.indexOf(' ');
            registry.counter("jllm.limit.hits", "limit", sp > 0 ? detail.substring(0, sp) : "unknown").increment();
        }
    }

    private void agent(HookContext c) {
        String agent = agentOf(c);
        registry.counter("jllm.agent.runs", "agent", agent, "outcome", outcome(c.isError())).increment();
        if (c.isError()) registry.counter("jllm.agent.errors", "agent", agent).increment();
    }
}
