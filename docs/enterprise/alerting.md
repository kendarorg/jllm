# Alerting recipe

What to alert on for a pilot, and where each signal comes from. Every name below was taken from the code. Where jllm
emits no signal for a condition it is marked **gap**: do not pretend to alert on it.

Three kinds of source exist:

| Source | Always there | How to read it |
|---|---|---|
| Application log (SLF4J, the logger is the class name) | yes | your log shipper; alert on a text match and the level |
| Audit events (`jllm.audit.store` `file` or `sql`) | yes, unless `jllm.audit.store=none` | `GET /api/admin/audit?action=<prefix>` (admin), or the JSON lines `audit-YYYY-MM-DD.jsonl` (fields `at`, `actor`, `action`, `target`, `detail`, `node`, `chatId`), or the SQL table `audit_events` |
| Metrics (Micrometer or OpenTelemetry) | **no**: the `jllm-web` jar does not include the `jllm-micrometer` or `jllm-otel` plugins | add the plugin and a registry ([Observability](observability.md)); then the names below exist |
| Health probe | yes | `GET /api/health/ready` ([Deployment](deployment.md#health-probes)) |

## Signal map

| Condition | Signal | Name and where | Status |
|---|---|---|---|
| Tool-argument validator failures | log, WARN | `Input validator failed for tool '<name>', the call is refused: ...` (`ToolExecutor`). The call is refused and the model gets an invalid-arguments result; treat any occurrence as a defect in a tool schema or validator, or an attack attempt | log only, no metric or event |
| Sandbox create errors | log, WARN | `Sandbox container creation failed for <placement key> (user <id>): <reason>` (`ContainerRegistry`; the reason is cut at 300 characters). The tool call itself still returns its error to the model | log |
| | audit event | `sandbox.create.failed` (actor `system`, target the placement key, detail the reason): `GET /api/admin/audit?action=sandbox.create.failed` | event |
| | metrics | `jllm.sandbox.events{action=create.failed}` (Micrometer sandbox adapter) and `jllm.audit.events{action=sandbox.create.failed}` (Micrometer plugin); also `jllm.tool.errors{tool=...}` for the failing tool call | needs the metrics plugins |
| Provider 429 or 5xx | log, WARN, per retry | `<provider> API error <status> - retry <n> in <ms> ms` (`StreamingCall`; Anthropic prefix `Anthropic API error <status>`); after the retries are used: `Model call failed: <provider> API error <status>: ...` | log; the status is in the text |
| | metric | `jllm.llm.errors{agent}` counter and `jllm.llm.duration{outcome=error}` timer (all model errors, any cause) | **gap**: no metric per status code, so a 429 cannot be told from a timeout by metric. Retried attempts that then succeed leave only the log line |
| Budget hits, LiteLLM (provider side) | log, WARN, and `jllm.llm.errors` | `Model call failed: budget used up[, resets <date>]` (the proxy's budget error, not retried) | log text only, no dedicated metric or event |
| Budget hits, `cost-budget` (jllm's own estimate) | log, WARN | `User <id> blocked by the cost budget: Budget of $<n> <period> used`, once per user and period (kept in memory: a restart may repeat it) | log |
| | audit event | `budget.blocked` (actor `system`, target the user, detail the message), same once per user and period | event |
| | chat | the run ends with an `error` event to the chat client carrying `budget: true`, message `Budget of $<n> <period> used`; there is no model call, so `jllm.llm.errors` is not incremented | the user sees it |
| | metric | `jllm.audit.events{action=budget.blocked}` (Micrometer plugin) | needs the plugin |
| Limit hits (role `limits`) | audit event | `limit.hit` (actor `anonymous` for the sign-in endpoints, else the user; target the user; detail the key and the limit), raised once per user, key and window, not per request. `GET /api/admin/audit?action=limit.hit` | event |
| | metric | `jllm.limit.hits{limit=<key>}` counter (Micrometer plugin, from the same audit event, so once per user, key and window) | needs the plugin. The HTTP 429 itself is visible in the proxy access log. Per user: `limitHits` in `GET /api/admin/active-users` counts every refusal |
| Audit write failures | log, WARN | `Audit write to <dir> failed (<n> records): ...` (file store), `Audit write failed (<n> records): ...` (SQL store), `Audit writer failed: ...`, `Audit queue full (<n> records): <m> records dropped so far` (only with `jllm.audit.onFull=drop`); with `jllm.audit.onWriteFailure=fail`: `Audit record <action> <target> not written, the event is denied: ...` (the operation was refused, see [Write failures](governance-and-audit.md#write-failures)) and `Approval <id> not recorded, rejected: ...` | log |
| | counter | `failures` in the answer of `GET /api/admin/audit/verify` (records not written since the process started) | poll it; per process |
| | metric | `jllm.audit.failures` counter (Micrometer plugin; the audit plugin publishes its store, the counter reads its `failures()` at each scrape; absent when the audit store is off) | needs the plugin. Alert on any increase: with `log` each one is a lost record, with `fail` a refused operation. Dropped records (`jllm.audit.onFull=drop`) are only the log line |
| Audit chain broken or rewritten | probe | `GET /api/admin/audit/verify`: `ok` false, `brokenAt` and `message` name the record (a link that does not hold, or a record that does not match an `audit.anchor`) | poll it (it reads the whole trail: hourly or daily, not every minute) |
| Audit anchors missing | log, WARN | `Audit anchor failed: ...` | log |
| | SIEM | no `audit.anchor` record arrived for longer than two `jllm.audit.anchorInterval` while other records did; or `lastAnchor` in the verify answer differs from the newest anchor the SIEM holds ([Chain anchors](governance-and-audit.md#chain-anchors)) | a SIEM rule; no metric |
| SIEM forwarding lag (`jllm.audit.siem.type` set) | poll | `GET /api/admin/audit/forwarding`: per sink `pending` (records not yet delivered: newest `seq` minus the cursor) and `ageMs` (how long the cursor has not moved while records are pending; 0 when nothing is pending). Suggested: warn at `pending > 1000` or `ageMs > 300000` (5 min), page at `ageMs > 1800000` (30 min). Nothing is lost while it lags: the rows stay in `audit_events` and retention keeps them | poll it; shared by every server on the database |
| | metric | `jllm.audit.forward.pending` and `jllm.audit.forward.age` (seconds) gauges (Micrometer plugin): the most behind sink, read from the database at each scrape; 0 without forwarding | needs the plugin |
| | log, WARN | `SIEM forward failed (<n> records from seq <s> kept for the next attempt): ...` (at most once a minute; every failed send is retried), `SIEM forwarding cannot read the audit store: ...`, and `Audit retention held back by the delivery cursor of '<sink>' ...` (a cursor nobody ships anymore keeps rows from being purged) | log |
| Readiness down | probe | `GET /api/health/ready` answers 503 `{"status":"not-ready"}`; per check detail only for admins in `GET /api/admin/health`. Maintenance mode also makes it not ready | probe; no metric |

Related signals worth the same alert path: audit `auth.signin.failed` (spikes), `auth.provision.refused` (the user cap of
an open instance is reached), `runs.disable` and `user.disable` (someone pulled a switch: check who and why),
`litellm.sync.failed` (a user's key could not be updated), `user.delete.data` with a failed step, `backup.create` missing
for longer than the schedule.

## Recipes

Probe and log alerts need no jllm change. The examples are generic: adapt them to your tools.

```yaml
# Prometheus blackbox exporter: readiness down for 2 minutes
- alert: JllmNotReady
  expr: probe_success{job="jllm-ready"} == 0
  for: 2m
```

```
# Log shipper (any): alert when one of these appears
Input validator failed for tool
Audit write .*failed
Audit queue full
not written, the event is denied
Audit anchor failed
Model call failed: .*API error (429|5\d\d)
Model call failed: .*budget used up
Sandbox container creation failed
blocked by the cost budget
SIEM forward failed
Audit retention held back by the delivery cursor
```

```yaml
# Prometheus, with the Micrometer plugin: SIEM delivery stalled or far behind
- alert: JllmSiemForwardingStalled
  expr: max(jllm_audit_forward_age_seconds) > 1800
  for: 5m
- alert: JllmSiemForwardingBehind
  expr: max(jllm_audit_forward_pending) > 1000
  for: 15m
```

```sh
# Cron: limit hits and audit failures every 5 minutes (an admin session cookie; there is no API token)
curl -fsS -b jllm.cookie "$JLLM/api/admin/audit?action=limit.hit&from=$(date -u -d '-5 min' +%FT%TZ)"
curl -fsS -b jllm.cookie "$JLLM/api/admin/audit/verify"   # alert on .ok == false or .failures > 0
# compare .lastAnchor.id/.hash with the newest audit.anchor in the SIEM (target, detail.hash): alert when they differ
curl -fsS -b jllm.cookie "$JLLM/api/admin/audit/forwarding"   # alert on any .sinks[].ageMs > 1800000
```

With the Micrometer plugin (and an exporter such as Prometheus on your registry) the counters are `jllm.llm.errors`,
`jllm.tool.errors`, `jllm.agent.errors`, `jllm.llm.cost`, `jllm.limit.hits` (tag `limit`), `jllm.audit.events` (tag
`action`: every audit event, for example `budget.blocked` and `sandbox.create.failed`), `jllm.audit.failures`,
`jllm.audit.forward.pending` and `jllm.audit.forward.age` (gauges, SIEM delivery lag),
`jllm.sandbox.events` (tag `action`, including `create.failed`), `jllm.sandbox.containers` (gauge, tag `host`); an alert on the rate of
`jllm.llm.errors` covers provider trouble in general. Several nodes: alert on a rising `jllm.cluster.errors`, any
`jllm.cluster.fail.open` and any `jllm.runs.failovers`, and on `jllm.snapshot.lag` far above the usual step time
([Observability](observability.md)).

## Gaps to close before the open test

Status page and alerts for spend and abuse (`E29`) now have a signal for every item the first version of this page listed
as a gap, except: a per-status model error metric (a 429 cannot be told from a timeout by metric; the log line has the
status), and the `jllm-web` jar still has no metrics module (add `jllm-micrometer` and a registry, see
[Observability](observability.md)). The counters of `limit.hit`, `budget.blocked` and `sandbox.create.failed` come from
audit events, so with `jllm.audit.store=none` the log lines are the only signal.
