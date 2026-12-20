# Per-role limits

Limits that depend on the role of a user. They live in the free `settings` of a role (`GET /api/admin/roles/{name}/settings`,
`PUT|DELETE .../settings/{feature}`, or the role editor). A bad value is refused with `400` on save.

> **Not the user run limits.** The model limits (`litellm`) are enforced by the LiteLLM proxy on a user's virtual key and
> chosen by role (`LiteLlmLimits`). The run limits of a user (`UserLimits`: sub-agent and `task` timeouts, extra turns, a
> cost budget override) are a different thing, set by an admin per user ([Identity and access](identity-and-access.md)).

## `limits`: per-user rate limits

Limits counted by this server, for each user of the role separately (a user never uses up another one's allowance, even
in the same role). Every key defaults to 0 = no limit; an entry with no key above 0 stores nothing. Editor: *Limits* in the
role editor. Saving validates the entry (`400` for an unknown key, a negative or non-integer value). A role change, or a
change of the limits, applies at the next request of each user. The `admin` role has its own `limits` (default none).

| Key | Counts | Where it is enforced |
|---|---|---|
| `requestsPerMinute` | authenticated API requests | the gate of every `/api/**` call except the health probes |
| `runsPerHour` | chat turns and flow runs started | a chat turn answers `429` before it starts; every run is also counted by a `PRE_AGENT hook |
| `concurrentRuns` | runs in flight of the user, in all their chats | the same two places |
| `toolCallsPerDay` | tool calls, all chats | `PRE_TOOL` hook: the call is denied with a message the model sees |
| `sandboxMinutesPerDay` | wall time of the `bash` tool (the sandbox command runner) | `POST_TOOL` adds the time; the next `bash` call is denied while the day's time is used up |
| `uploadBytesPerDay` | bytes uploaded through the files API | the upload (a file larger than the whole limit never fits) |
| `chats` | chats owned, in total | chat create |

```json
{ "requestsPerMinute": 120, "runsPerHour": 30, "concurrentRuns": 2, "toolCallsPerDay": 2000,
  "sandboxMinutesPerDay": 60, "uploadBytesPerDay": 104857600, "chats": 50 }
```

Per minute, hour and day limits are token buckets: they refill continuously at limit per window, so after a burst the
user gets one more call every window/limit. Counters sit behind the `RateLimiter` interface: with `jllm.cluster=memory`
`InMemoryRateLimiter` counts per node (a restart clears them, several nodes each count their own); with
`jllm.cluster=redis` `SharedRateLimiter` keeps one token bucket per user and key in Redis, on the server's clock, so the
limit holds over every node. While Redis is down the check fails open: the call is let through, counted
(`jllm.cluster.fail.open`, and `fail-open` in the admin health detail) and logged once a minute. `concurrentRuns` counts
the runs of the user on every node (the run leases). Sandbox time is charged after the command ends, so one command can
overshoot.

**Over the limit** the API answers `429` with `Retry-After` (seconds, left out when waiting does not help, as for
`chats`) and

```json
{ "error": "rate_limited", "limit": "requestsPerMinute", "retryAfter": 12 }
```

A tool, sandbox or run limit hit inside a run is shown to the model and the user as a denial with the same text. The
first refusal of a user and key in a window is raised as the `AUDIT` event `limit.hit` (target: the user; detail: the key
and the limit), not one per request.

`GET /api/me/limits` returns the limits of the caller's role and what is used now (`used`, and `resetsInSeconds` for the
buckets).

**Sign-in endpoints** (nobody signed in): `jllm.web.rateLimit.anonymousPerMinute` (default 0 = none; also
`jllm.web.rate-limit.anonymous-per-minute` or `JLLM_WEB_RATE_LIMIT_ANONYMOUS_PER_MINUTE`) limits calls per client address
to `/api/login`, `/auth/oidc/login`, `/auth/oidc/callback` and `/oauth/callback`, with the same `429`
(`limit: "anonymousPerMinute"`). The sign-in lock-out (`LoginThrottle`) stays as it is. The address is the peer address,
or the forwarded one behind `jllm.web.trusted-proxies`.

Model tokens and spend are not counted here: use `litellm` and `cost-budget`.

## `litellm`: model limits

Applied to the user's virtual key ([LiteLLM guide](../guides/litellm.md)). A field left out is no limit. A role without a
`litellm` entry uses `jllm.litellm.default-limits`. Editor: *Model limits* in the role editor. The key is made in the background after the first sign-in, so a new user may see the connect error for a moment; role changes update it in the background too.

| Field | Type | Rule |
|---|---|---|
| `max_budget` | number | USD, `>= 0` |
| `budget_duration` | text | a positive whole number (up to 6 digits) and `s`, `m`, `h`, `d` or `mo` (`30d`); needs `max_budget`; absent: the budget never resets |
| `rpm_limit` | integer | requests per minute, `> 0` |
| `tpm_limit` | integer | tokens per minute, `> 0` |
| `models` | text array | model aliases the key may use; absent: all |
| `team_id` | text | LiteLLM team of the key; absent: none (the key keeps its own budget) |

Unknown fields are refused. Saving the limits updates the keys of all users of the role; changing a user's role updates
that user's key.

```json
{ "max_budget": 10, "budget_duration": "30d", "rpm_limit": 60, "models": ["gpt-4.1"] }
```

## `cost-budget`: estimated cost

`limitUsd`, `period`, `warnAtPercent`, `action`, `unpricedTurnUsd` (>= 0, default 0), `blockUnpriced` (boolean, default `false`): checked by JLLM before each turn against the provider `pricing`
estimate ([Observability](observability.md#cost-control)). Independent of `litellm`; the proxy's budget stays
authoritative for its keys.

**The budget is not a hard limit: one turn more is allowed.** A turn is admitted (atomically, also across server nodes
with SQL) while the spend, turns in flight included, is below the limit, so the last admitted turn can end above it, and
parallel turns (sub-agents, several chats of one user) start only while the spend is below the limit. A turn reserves
the user's average turn cost (at least 1% of the limit) until its real cost is settled or the turn is cancelled or fails;
a crash in between leaves the reserved amount counted until an admin resets the spend or the period ends. Only the limits of
the user's LiteLLM key (`litellm`: `max_budget`, `rpm_limit`, `tpm_limit`) are a hard limit, enforced by the proxy;
use them when the limit must hold.

`unpricedTurnUsd` is the cost charged for each turn of a model without `pricing`, on top of the priced cost (0 = such
turns are free for the budget). With `action: block` the budget fails closed: when the spend ledger or the budget cannot
be read, the turn is refused with "Budget cannot be verified right now" (logged as WARN once per user and period);
`warn` budgets go on (the turn is allowed, WARN in the log). The same holds for a user whose budget cannot be resolved
and who was not known (from an earlier turn) to have a `block` budget: the turn goes on. Cost the ledger fails to settle is lost (WARN in the log);
the reserved amount stays counted.

`blockUnpriced` (default `false`, also with `action: block`): when `true`, the turns of a user are refused once the
ledger holds an unpriced turn for the budget period ("Budget of $X for this month cannot be enforced: a model without
pricing was used"), whatever the `action`. The model of a turn is known only after the call, so the first unpriced turn
of the period runs; the refusal also applies to priced models until the period ends, the spend is reset (Spend tab) or
the provider is priced. A call with the user's own key is not unpriced. Role editor: *Cost budget*.

## Other role settings

`idp` ([role mapping](idp-role-mapping.md)), `sandbox` ([Sandboxes](../guides/sandbox.md)) and `own-provider-keys`
(whether a user may enter their own provider keys; it never applies to a `provisioned` provider, whose key is always made
by the server).
