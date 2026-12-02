# Observability

The library depends on `slf4j-api` only: no Micrometer, no OpenTelemetry. It reports through two small interfaces,
and the adapters below are **recipes**, not shipped modules.

## Metrics

`HarnessMetrics` is called for every model call, token usage, tool call, turn, compaction, context action and
approval. `HarnessPricing` turns token counts into an estimated cost (USD per million tokens).

Model calls, token usage and credential use carry `user`: the id of the user the call ran for, or `null` when it ran
for nobody (a startup probe, a host without users). Use it as a tag only if the number of users is small: every value
is a separate time series. The user id is never the credential.

```java
builder.metrics(new HarnessMetrics() {
    public void modelCall(String user, Duration d, String outcome) { }   // ok, error, cancelled
    public void tokens(String user, Usage u) { }
    public void credential(String user, String provider, String kind) { } // kind: user or shared
    public void toolCall(String tool, String outcome, Duration d) { }
    public void turn() { }
    public void compaction(int tier) { }
    public void context(String kind) { }
    public void approval(String kind, boolean approved) { }
});
builder.pricing(new HarnessPricing(3.0, 15.0, 0.30, 3.75));
```

### Recipe: Micrometer

```java
final class MicrometerMetrics implements HarnessMetrics {
    private final MeterRegistry r;
    MicrometerMetrics(MeterRegistry r) { this.r = r; }
    public void modelCall(String user, Duration d, String outcome) { r.timer("jllm.model.call", "outcome", outcome).record(d); }
    public void toolCall(String tool, String outcome, Duration d) {
        r.timer("jllm.tool.call", "tool", tool, "outcome", outcome).record(d);
    }
    public void tokens(String user, Usage u) {
        r.counter("jllm.tokens", "type", "input").increment(u.inputTokens());
        r.counter("jllm.tokens", "type", "output").increment(u.outputTokens());
        r.counter("jllm.tokens", "type", "cache_read").increment(u.cacheReadTokens());
        r.counter("jllm.tokens", "type", "cache_write").increment(u.cacheCreationTokens());
    }
    public void turn() { r.counter("jllm.turns").increment(); }
    public void compaction(int tier) { r.counter("jllm.compactions", "tier", String.valueOf(tier)).increment(); }
    public void context(String kind) { r.counter("jllm.context", "kind", kind).increment(); }
    public void approval(String kind, boolean ok) {
        r.counter("jllm.approvals", "kind", kind, "approved", String.valueOf(ok)).increment();
    }
}
```

The sandbox callbacks (`sandboxEvent`, `sandboxContainers`) are shipped: `MicrometerSandboxMetrics` in `jllm-micrometer`, wired by
`jllm-micrometer-spring-starter` as `jllm.sandbox.events` (tag `action`) and `jllm.sandbox.containers`.

Keep tag values low-cardinality: tool names and outcomes are, chat ids are not. `context(String)` has a default empty
implementation; the other methods are required.

## Tracing

`POST_LLM` and `POST_TOOL` hooks carry `durationMs`, `usage` and an error flag, which is all a tracer needs. The
OpenTelemetry sketch is in [EXTENDING](../guides/extending.md#tracing): a plugin registers the two hooks and creates a
span per model call and per tool call.

## Logs

Logging goes through SLF4J; bring your backend. For a durable record of what the agent did, record events or use hooks
([Governance and audit](governance-and-audit.md)) rather than relying on application logs.

## Cost control

Pricing gives an estimate per chat. Limits that bound spend: `maxTurns` (model calls per user turn), `maxTokens`
(output per response), the context window with its compaction strategy, and a cheaper fast model for summaries and
classification ([CACHES](../reference/caches.md)). Tools are sorted once and fixed per chat, so the provider's prompt
cache stays valid.
