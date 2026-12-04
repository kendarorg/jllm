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
user gets one more call every window/limit. Counters sit behind the `RateLimiter` interface; the only implementation, `InMemoryRateLimiter`, is per node: a restart
clears them, and behind several nodes each node counts its own (a shared Redis implementation is on the TODO). Sandbox time is charged after the command ends, so one command can overshoot.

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

`limitUsd`, `period`, `warnAtPercent`, `action`, `unpricedTurnUsd` (>= 0, default 0): checked by JLLM before each turn against the provider `pricing`
estimate; one turn can overshoot ([Observability](observability.md#cost-control)). Independent of `litellm`; the proxy's
budget stays authoritative for its keys.

`unpricedTurnUsd` is the cost charged for each turn of a model without `pricing`, on top of the priced cost (0 = such
turns are free for the budget). With `action: block` the budget fails closed: when the spend ledger or the budget cannot
be read, the turn is refused with "Budget cannot be verified right now" (logged as WARN once per user and period);
`warn` budgets go on. Spend the ledger fails to write is kept in memory, counted by the next checks and written with
the next successful call; it is lost if the server restarts first (WARN in the log).

## Other role settings

`idp` ([role mapping](idp-role-mapping.md)), `sandbox` ([Sandboxes](../guides/sandbox.md)) and `own-provider-keys`
(whether a user may enter their own provider keys; it never applies to a `provisioned` provider, whose key is always made
by the server).
