# LiteLLM: per-user keys and limits

A [LiteLLM](https://docs.litellm.ai) proxy can sit between JLLM and the model vendors. JLLM then makes one **virtual key per
user**, with the limits of the user's role (spend budget, requests and tokens per minute, allowed models). The proxy
enforces them; JLLM builds no price tables or rate limiting for these keys.

Provider `type` is `litellm` (module `jllm-harness-llm-litellm`): an OpenAI-compatible client that also sends attribution
fields and reads the cost the proxy reports. The role settings are in [Per-role limits](../enterprise/role-limits.md).

## Deployment

- The operations team runs the proxy. JLLM ships no proxy bundle. **Pin the version** (an exact release or an image
  digest), check its security advisories, and run it isolated: it holds the vendor keys, JLLM holds only the master key
  and the virtual keys.
- JLLM calls `/key/generate`, `/key/update`, `/key/delete` and `/user/info`. Re-check them when you upgrade the proxy.

## Settings

Server (`jllm.litellm.*`, `application.properties`). Both `url` and `master-key` are needed, else nothing is provisioned:

| Property | Meaning |
|---|---|
| `jllm.litellm.url` | the proxy root, `http://host:4000` (not `/v1`) |
| `jllm.litellm.master-key` | the master key as an `${ENV_VAR}` reference, never the key itself (a literal is refused) |
| `jllm.litellm.master-key-env-allow` | names (wildcards) the master key reference may use; default `LITELLM_MASTER_KEY` |
| `jllm.litellm.timeout-seconds` | timeout of a call to the proxy's management API; default 5 |
| `jllm.litellm.default-limits.max-budget` | USD; the limits of a role without a `litellm` setting |
| `jllm.litellm.default-limits.budget-duration` | `30d`, `12h`, `1mo`... |
| `jllm.litellm.default-limits.rpm-limit`, `.tpm-limit`, `.models`, `.team-id` | as in [Per-role limits](../enterprise/role-limits.md) |

The master key variable is checked against `jllm.litellm.master-key-env-allow` only. It is separate from
`jllm.admin.provider-env-allow` (default `*_API_KEY`, `*_API_TOKEN`, `JLLM_PROVIDER_*`), which governs the `${ENV_VAR}` an
admin may put in a provider `apiKey`: the default provider allowlist does not match `LITELLM_MASTER_KEY`, so no provider
can reference the master key. If the master key variable also matches the provider allowlist the server refuses to start
(name another variable or narrow that allowlist). The master key is never logged, audited, stored in the settings or the
user store, or shown.

Provider (Admin, Providers tab, or `providers[]` of the settings):

```json
{ "providers": [
  { "name": "litellm", "type": "litellm", "baseUrl": "http://litellm:4000/v1", "model": "gpt-4.1",
    "userAuth": "token", "provisioned": true }
] }
```

- `model` is a LiteLLM model alias. `baseUrl` defaults to `http://localhost:4000/v1`.
- `provisioned: true` is accepted only for `type: litellm` with `userAuth: token`. The key of each user is made by the
  server and stored as that user's credential (`provider:<name>`). Users cannot enter or replace a key (`403`); the
  Connections tab shows *key managed by the server* instead of a key field.

## When keys are made, updated and removed

| Event | Effect |
|---|---|
| First sign-in (password or OIDC, new or existing user), or a user created by an admin | a key is made when the user has none. Best effort: a failure is logged and audited and never breaks the sign-in. It is made in the background (a pool of 2 threads, queue of 256; a full queue is a failure, audited as `litellm.sync.failed`): the sign-in returns at once, and until the key lands the user gets the connect error. The call to the proxy times out after `jllm.litellm.timeout-seconds` (5) |
| Role of a user changed (admin, or the [IdP role mapping](../enterprise/idp-role-mapping.md)) | the key is updated to the limits of the new role, in the background |
| Limits of a role saved | the keys of all users of the role are updated, in the background |
| User deleted or expired | the `litellm-key` lifecycle step deletes the key by alias. A failure blocks the delete (500, retry) |
| `POST /api/admin/litellm/sync[?user=<id>]` | makes or updates the key of one user, or of everybody, now. The answer has `users`, `created`, `updated` and `failed` (user and reason, never a key) |
| `GET /api/admin/litellm/status` | `configured`, `providers`, `users`, `usersWithKey`, `defaultLimits`, `lastSync` |

Both endpoints are admin only. Without a configured proxy, or without a provider flagged `provisioned`, the sync answers `409`; an unknown `user` is `404`. Creation is idempotent: when `/key/generate` is refused with 400 or 409, the proxy is asked (`GET /key/list?key_alias=<alias>&return_full_object=true`) whether the alias exists; only then the key of the alias is deleted and made again. The error text is not parsed; a refusal for another reason (alias free) or a failing lookup is reported as the failure. A user without a key (a
failed create) gets the *connect your account* error until an admin runs the sync.

## Runs without a key

A call uses the credential of the user it runs for. A run with **no user**, or whose **owner was deleted**, gets the
connect error. It never uses the global key, unless the provider has `allowGlobalFallback: true`. A 401 never falls back.
A shared chat is billed to the user who sends the turn, with that user's key. Deleting a user also cancels and removes
their flow runs (`flow-runs` lifecycle step), so no run outlives its owner.

## What the proxy is told

Every request carries `user` (the JLLM user id, when the call has a caller) and `metadata`: `jllm_chat_id` and `jllm_credential` (`user` or `shared`).
The `key_alias` and `user_id` of a virtual key are the JLLM user id.

## Errors and cost

- A budget-exhausted answer of the proxy is a budget error: not retried, not passed to the next provider of the fallback
  chain, whether it comes as an error status, an error body in a `200` response or an error chunk of a stream (recognised by the same text and JSON patterns, no model call). The message says the budget is used up and, when known from the proxy, when it resets. An RPM or TPM 429 is
  retried like any provider's, honouring `retry-after`.
- The `x-litellm-response-cost` response header is the cost of a call and replaces the local price estimate (when it is missing or not a number the local estimate stays; a call made with a user's own key costs 0).
- Settings, Connections tab: spent, remaining and reset time of the user's budget, read from the proxy and cached for about
  30 s.

Limits of this support: the cost header may be absent on a
streamed answer (the local estimate then applies).

## CLI

The CLI is single user: no roles, no provisioning. Use a `litellm` provider with a key from the environment, or
`/login provider:litellm` (typed without echo). Limits are the proxy's; a budget error is shown as a plain message.
`/providers` lists the providers (default, active, order, whether a key is present; never the key).

## Audit

`litellm.key.create`, `litellm.key.update`, `litellm.key.delete`, `litellm.sync` and `litellm.sync.failed` on the `AUDIT`
hook ([Governance and audit](../enterprise/governance-and-audit.md)). Details never contain a key.

## Provider admin endpoints

Admin only: `POST /api/admin/providers/{name}/test` (one small call; always 200 with `ok` and `error`),
`GET|PUT /api/admin/providers/_default` (the provider the harness starts with) and `PUT /api/admin/providers/_order` (the
fallback chain). The Providers tab has Test, default and reorder controls.
