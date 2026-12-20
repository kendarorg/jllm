# Observability

The library depends on `slf4j-api` only: no Micrometer, no OpenTelemetry. It reports through two small interfaces,
and the adapters below are **recipes**, not shipped modules.

## Metrics

`HarnessMetrics` is called for every model call, token usage, tool call, turn, compaction, context action and
approval. The `pricing` of the provider that answered turns token counts into an estimated cost (see
[Cost control](#cost-control)).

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

The sandbox, run, snapshot and failover callbacks are shipped: `MicrometerSandboxMetrics` in `jllm-micrometer`, wired by
`jllm-micrometer-spring-starter`. Every node exports its own values; tell the nodes apart by the scrape target or a
common tag (`management.metrics.tags.node=...`).

| Meter | Type, tags | What |
|---|---|---|
| `jllm.sandbox.events` | counter, `action` | sandbox lifecycle events (`start`, `stop`, `backup`, `remove`, `drop`, `sweep`) |
| `jllm.sandbox.containers` | gauge, `host` | containers this node tracks per docker host (`default`: the main one) |
| `jllm.runs.active` | gauge | chat runs in progress on this node |
| `jllm.runs.failovers` | counter, `outcome` | runs this node took over from a dead node (`resumed`, `restarted`, `finished`) |
| `jllm.snapshot.size`, `jllm.snapshot.added` | summaries in bytes, `reason` | workspace size of a stored snapshot and the bytes it added to the store (`step`, `run-end`, `backup`) |
| `jllm.snapshot.duration` | timer, `reason` | download from the container and save |
| `jllm.snapshot.lag` | timer, `outcome` | at each snapshot attempt (`taken`, `busy`, `failed`), how long the workspace had changes no snapshot held |
| `jllm.cluster.errors` | function counter | calls of this node that did not reach Redis (0 with `jllm.cluster=memory`) |
| `jllm.cluster.fail.open` | function counter | checks let through while Redis was down (rate limits) |

The last two come from `MicrometerPlugin`, which reads the `Cluster` the host published. Alerts worth having: a rising
`jllm.cluster.errors`, any `jllm.cluster.fail.open`, `jllm.snapshot.lag` far above the step time, and any
`jllm.runs.failovers`.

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

Prices are set per provider, in `providers[].pricing` of the settings (LiteLLM keys, USD per token):

```json
{"name": "claude-sonnet", "type": "anthropic", "model": "claude-sonnet-5-5",
 "pricing": {"input_cost_per_token": 0.000003, "output_cost_per_token": 0.000015,
             "cache_read_input_token_cost": 0.0000003, "cache_creation_input_token_cost": 0.00000375}}
```

Reasoning (thinking) tokens are part of the output count; the provider reports them where it can (OpenAI
`reasoning_tokens`, Gemini `thoughtsTokenCount`; Anthropic does not split them). When a provider reports none but
returned reasoning text, the count is estimated from the text (4 characters per token, `estimatedReasoningTokens`);
an estimate is always priced as output. They are priced as output unless the
provider sets `output_cost_per_reasoning_token`, in which case that price replaces the output price for them.

An absent key or an absent `pricing` means unpriced; an explicit `0` means free. Unknown keys are rejected. Each turn is
priced with the provider that answered (fallbacks included) and added to the chat's `costUsd`; turns of an unpriced
provider are counted in `unpricedTurns` and shown as partial (`$1.23+ (2 turns unpriced)`). The web admin sets prices
in the Providers tab; the CLI with `/price`. The cost is an estimate, for display and for the budgets below.

Cost metrics: the `jllm-micrometer` plugin counts `jllm.llm.cost` (USD estimate, tag `agent`), `jllm.llm.unpriced`
and `jllm.llm.tokens` with `type=reasoning`; the `jllm-otel` plugin sets `jllm.usage.cost_usd`,
`jllm.usage.reasoning_tokens` and `jllm.usage.unpriced` on each `chat` span. A host's own `HarnessMetrics.tokens`
receives the same `Usage`, with `costUsd` and `reasoningTokens`.

Role budgets (web): role setting `cost-budget`
`{"limitUsd": 50, "period": "day|week|month|total", "warnAtPercent": 80, "action": "block|warn", "unpricedTurnUsd": 0, "blockUnpriced": false}` (defaults: month,
80, block, 0, false). `unpricedTurnUsd` is charged for each turn of a model without pricing (0 = free); `blockUnpriced: true`
refuses the turns that follow an unpriced one in the budget period (the model is known only after the call, so the first
one runs; an admin reset of the spend lifts it). A `block` budget fails closed
("Budget cannot be verified right now") when the spend ledger cannot be read. It fails open (the turn goes on, WARN in the
log) for a `warn` budget, and for a user whose budget cannot be resolved and who was not known to have a `block` budget. Every user of the role has their own allowance per period (UTC); an admin can override one user with
`budgetUsd` in the user's limits. A user's spend is the sum over all providers; their own provider keys are not
charged. It is checked before each model turn: with `block` the run stops with an error and no model call, with `warn`
a notice appears. A turn is admitted while the spend, turns in flight included, is below the limit (atomically, also across nodes with SQL), so one turn more than the limit is allowed. A turn reserves the user's average turn cost (at least 1% of the limit) until its real cost is settled; a crash in between leaves that amount counted until the spend is reset or the period ends. The budget is not a hard limit: only the limits of the LiteLLM key are enforced by the proxy. A run with no user (CLI) has no
budget. Budgets use the estimate and need priced providers; LiteLLM budgets stay authoritative for LiteLLM keys.
Admin, Spend tab (`GET /api/admin/spend?period=`, `POST /api/admin/users/{id}/spend/reset`) shows and resets the
spend; a user's own figure is `GET /api/me/usage`. Spend is kept by a `SpendingManager` (files, or the SQL table
`user_spend`).

Limits that bound spend: `maxTurns` (model calls per user turn), `maxTokens`
(output per response), the context window with its compaction strategy, and a cheaper fast model for summaries and
classification ([CACHES](../reference/caches.md)). Tools are sorted once and fixed per chat, so the provider's prompt
cache stays valid.
