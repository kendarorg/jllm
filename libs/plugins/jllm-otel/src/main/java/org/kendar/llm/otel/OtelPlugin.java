package org.kendar.llm.otel;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanBuilder;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import org.kendar.llm.harness.hooks.HookContext;
import org.kendar.llm.harness.hooks.HookEvent;
import org.kendar.llm.harness.hooks.HookResult;
import org.kendar.llm.harness.llm.Usage;
import org.kendar.llm.harness.plugin.HarnessPlugin;
import org.kendar.llm.harness.plugin.PluginDescriptor;
import org.kendar.llm.harness.plugin.PluginRegistrar;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * OpenTelemetry spans from the hooks: {@code invoke_agent <agent>} from PRE_AGENT to POST_AGENT (a sub-agent is a child
 * of the agent that started it), and under the running agent of the chat one {@code chat} span per model call and one
 * {@code execute_tool <tool>} span per tool call. The last two are created when the call is over, back-dated by
 * {@code durationMs}. Attributes follow the GenAI semantic conventions ({@code gen_ai.*}) plus {@code jllm.chat.id}.
 * <p>
 * Without an argument the plugin uses {@link GlobalOpenTelemetry} (set by the OpenTelemetry Java agent or by an SDK
 * registered globally) when it is installed; without any SDK the spans are no-ops.
 * <p>
 * A tool call carries no agent name: its parent is the innermost agent open in the chat, which is exact for a single
 * running agent and approximate while several sub-agents of one chat run in parallel.
 */
public final class OtelPlugin implements HarnessPlugin {

    static final String SCOPE = "org.kendar.llm.jllm";
    static final AttributeKey<String> OPERATION = AttributeKey.stringKey("gen_ai.operation.name");
    static final AttributeKey<String> AGENT_NAME = AttributeKey.stringKey("gen_ai.agent.name");
    static final AttributeKey<String> TOOL_NAME = AttributeKey.stringKey("gen_ai.tool.name");
    static final AttributeKey<Long> INPUT_TOKENS = AttributeKey.longKey("gen_ai.usage.input_tokens");
    static final AttributeKey<Long> OUTPUT_TOKENS = AttributeKey.longKey("gen_ai.usage.output_tokens");
    static final AttributeKey<Long> CACHE_READ = AttributeKey.longKey("jllm.usage.cache_read_tokens");
    static final AttributeKey<Long> CACHE_CREATION = AttributeKey.longKey("jllm.usage.cache_creation_tokens");
    static final AttributeKey<Long> REASONING = AttributeKey.longKey("jllm.usage.reasoning_tokens");
    static final AttributeKey<Double> COST_USD = AttributeKey.doubleKey("jllm.usage.cost_usd");
    static final AttributeKey<Boolean> UNPRICED = AttributeKey.booleanKey("jllm.usage.unpriced");
    static final AttributeKey<String> CHAT_ID = AttributeKey.stringKey("jllm.chat.id");
    static final AttributeKey<String> ERROR_TYPE = AttributeKey.stringKey("error.type");

    private final OpenTelemetry configured;
    private volatile Tracer tracer;
    private final Map<String, Deque<Open>> open = new ConcurrentHashMap<>();

    private record Open(String agent, Span span) {
    }

    /** Uses {@link GlobalOpenTelemetry}, looked up when the plugin is installed. */
    public OtelPlugin() {
        this(null);
    }

    /** @param openTelemetry the instance to use; null for {@link GlobalOpenTelemetry} */
    public OtelPlugin(OpenTelemetry openTelemetry) {
        this.configured = openTelemetry;
    }

    @Override
    public String id() {
        return "otel";
    }

    @Override
    public PluginDescriptor describe() {
        return PluginDescriptor.of("Sends OpenTelemetry spans of agents, model calls and tool calls to the "
                + "OpenTelemetry SDK or agent of the process.");
    }

    @Override
    public void install(PluginRegistrar r) {
        tracer = (configured != null ? configured : GlobalOpenTelemetry.get()).getTracer(SCOPE);
        r.hook(HookEvent.PRE_AGENT, c -> {
            agentStart(c);
            return HookResult.allow();
        });
        r.hook(HookEvent.POST_LLM, c -> {
            llm(c);
            return HookResult.allow();
        });
        r.hook(HookEvent.POST_TOOL, c -> {
            tool(c);
            return HookResult.allow();
        });
        r.hook(HookEvent.POST_AGENT, c -> {
            agentEnd(c);
            return HookResult.allow();
        });
    }

    private static String key(String chatId) {
        return chatId == null ? "" : chatId;
    }

    private Span parentOf(String chatId) {
        Deque<Open> d = open.get(key(chatId));
        if (d == null) return null;
        synchronized (d) {
            return d.isEmpty() ? null : d.peekLast().span();
        }
    }

    private SpanBuilder builder(String name, String chatId, SpanKind kind, long durationMs) {
        SpanBuilder b = tracer.spanBuilder(name).setSpanKind(kind);
        Span parent = parentOf(chatId);
        b.setParent(parent == null ? Context.current() : Context.current().with(parent));
        if (chatId != null) b.setAttribute(CHAT_ID, chatId);
        if (durationMs > 0) b.setStartTimestamp(Instant.now().minusMillis(durationMs));
        return b;
    }

    private void agentStart(HookContext c) {
        if (HookContext.MAIN.equals(c.agent())) {
            Deque<Open> stale = open.remove(key(c.chatId())); // a previous run that never reported its end
            if (stale != null) synchronized (stale) {
                stale.descendingIterator().forEachRemaining(o -> o.span().end());
            }
        }
        Span s = builder("invoke_agent " + c.agent(), c.chatId(), SpanKind.INTERNAL, 0)
                .setAttribute(OPERATION, "invoke_agent").setAttribute(AGENT_NAME, c.agent()).startSpan();
        Deque<Open> d = open.computeIfAbsent(key(c.chatId()), k -> new ArrayDeque<>());
        synchronized (d) {
            d.addLast(new Open(c.agent(), s));
        }
    }

    private void agentEnd(HookContext c) {
        Deque<Open> d = open.get(key(c.chatId()));
        if (d == null) return;
        synchronized (d) {
            Iterator<Open> it = d.descendingIterator();
            int depth = 0;
            Open found = null;
            while (it.hasNext()) {
                Open o = it.next();
                depth++;
                if (o.agent().equals(c.agent())) {
                    found = o;
                    break;
                }
            }
            if (found == null) return;
            for (int i = 1; i < depth; i++) d.pollLast().span().end(); // children that never ended
            d.pollLast();
            if (c.isError()) {
                found.span().setStatus(StatusCode.ERROR);
                found.span().setAttribute(ERROR_TYPE, "agent_error");
            }
            found.span().end();
            if (d.isEmpty()) open.remove(key(c.chatId()), d);
        }
    }

    private void llm(HookContext c) {
        Span s = builder("chat", c.chatId(), SpanKind.CLIENT, c.durationMs())
                .setAttribute(OPERATION, "chat").setAttribute(AGENT_NAME, c.agent() == null ? HookContext.MAIN : c.agent())
                .startSpan();
        Usage u = c.usage();
        if (u != null) {
            s.setAttribute(INPUT_TOKENS, u.inputTokens());
            s.setAttribute(OUTPUT_TOKENS, u.outputTokens());
            s.setAttribute(CACHE_READ, u.cacheReadTokens());
            s.setAttribute(CACHE_CREATION, u.cacheCreationTokens());
            s.setAttribute(REASONING, u.reasoningTokens());
            s.setAttribute(COST_USD, u.costUsd());
            if (u.unpricedTurns() > 0) s.setAttribute(UNPRICED, true);
        }
        if (c.isError()) {
            s.setStatus(StatusCode.ERROR);
            s.setAttribute(ERROR_TYPE, "llm_error");
        }
        s.end();
    }

    private void tool(HookContext c) {
        Span s = builder("execute_tool " + c.tool(), c.chatId(), SpanKind.INTERNAL, c.durationMs())
                .setAttribute(OPERATION, "execute_tool").setAttribute(TOOL_NAME, String.valueOf(c.tool())).startSpan();
        if (c.isError()) {
            s.setStatus(StatusCode.ERROR);
            s.setAttribute(ERROR_TYPE, "tool_error");
        }
        s.end();
    }
}
