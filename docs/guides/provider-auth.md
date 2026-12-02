# Provider authentication

> **Terms.** In this guide a *model provider* is an LLM endpoint from the `providers` settings. The sign-in service is an *identity provider* ([Identity and access](../enterprise/identity-and-access.md)).

A model provider (`providers[]` in the settings) can authenticate with one global key, with a key each user enters, or with an
OAuth login each user makes. The administrator chooses per provider. The default is one global key.

| Mode | Credential | Set by | `userAuth` |
|---|---|---|---|
| Global key | `apiKey`, or `<TYPE>_API_KEY` in the environment | administrator, in the settings | absent (default) |
| Per-user key | each user's own API key | each user | `"token"` |
| Per-user OAuth | each user's own OAuth login | each user | `"oauth"` |

## Settings

```json
{ "providers": [
  { "name": "work-claude", "type": "anthropic", "apiKey": "${ANTHROPIC_API_KEY}",
    "userAuth": "token", "allowGlobalFallback": false },
  { "name": "team-gpt", "type": "openai", "userAuth": "oauth",
    "oauth": { "issuer": "https://login.example.com", "clientId": "jllm", "clientSecret": "${GPT_SECRET}" },
    "headers": { "OpenAI-Project": "proj_123" } }
] }
```

| Field | Meaning |
|---|---|
| `userAuth` | `token`, `oauth` or absent |
| `oauth` | Required for `userAuth: oauth`, refused otherwise. Same shape as the `oauth` block of a REST API. `clientSecret` only as `${ENV}`. The login is per user; `perUser: false` is refused. The flow `client_credentials` is accepted and gives a shared service token. |
| `allowGlobalFallback` | Default `false`. A user with no credential of their own may use the shared credential. With `userAuth: oauth` that is the shared OAuth login or service token only, never the global key. With `userAuth: token` it is the global key, which must exist. |
| `headers` | Extra static headers sent with every call (for example `anthropic-beta`, a project header). |
| `fast` | `true` marks the provider that serves the helper calls. It follows the same `userAuth` rules. |

## Which credential a call uses

Every model call uses the credential of the user it runs for, never another user's:

```
no userAuth                          -> the global key
the user has a credential            -> it (OAuth refreshed as needed); a 401 refreshes once, never the shared credential nor the global key
allowGlobalFallback, userAuth oauth  -> the shared OAuth login or service token only
allowGlobalFallback, userAuth token  -> the global key
no user (startup probe)              -> the global key only
otherwise                            -> the user is asked to connect
```

| Call | User |
|---|---|
| Chat turn, helpers of a chat (title, summary, compaction, tool selection, the `auto` classifier) | owner of the chat |
| Sub-agent, plugin tool that calls a model | owner of the parent chat |
| Flow task and flow classifier | the user the flow run is for, also when it runs unattended or is resumed later |

A user with no credential and no fallback gets *Connect your account for `<provider>`* in the chat (a `login_required`
event for front ends). A flow task fails with the same message; the user connects and resumes the run.

A provider in an `order` chain that cannot authenticate the user is skipped and the next one is tried with its own
rules. If none can, the first provider's connect prompt is shown. When the chain moves to another provider the chat
shows a warning.

## Shared OAuth credential

With `userAuth: oauth` and `allowGlobalFallback: true`, users who did not connect their own account use a shared
credential:

- an administrator login stored as the shared credential (authorization code flow, connected from the admin panel), or
- a service token from the `client_credentials` flow (`clientId` and `clientSecret` as `${ENV}`), fetched and renewed
  60 seconds before expiry, kept in memory only.

Per-user OAuth stays the default: without the fallback every user connects their own account.

| State | Meaning |
|---|---|
| `none` | no shared login and no service token |
| `connected` | a shared login is stored and usable |
| `expired` | the shared login expired and cannot be refreshed |
| `failed` | the last refresh or fetch failed (cleared by the next success or a new login) |
| `service-ok` | `client_credentials` is configured |

When the shared credential cannot be used, users relying on it get *Shared account for `<provider>` is unavailable:
connect your own account or contact the administrator*. It is never replaced by the global key. Users with their own
credential are not affected. A user whose own credential fails gets the connect prompt, not the shared credential.

## Using it

**Web.** Settings, Connections tab: a provider with `userAuth: token` shows a key field (write-only, never shown again),
*Test* (one small call with your credential) and *Remove*. A provider with `userAuth: oauth` has *Connect*. The state is
*connected*, *not connected* or *using the shared account* (the shared OAuth login, service token or global key). The
administrator can stop a role from entering its own key (role setting `own-provider-keys: false`; OAuth logins are not
affected). Deleting a user removes their credentials.

**Admin.** Admin panel, Providers tab (with a database or server-only configuration): add, edit and remove providers of
the settings document; choose the mode, the OAuth block, the fallback and the extra headers; see how many users are
connected to each provider, list them and revoke a credential; connect or disconnect the shared account and see its
state. `apiKey` and `clientSecret` accept only `${ENV_VAR}` references. A user's own credential always wins.

A change is applied to the running server (`AgentHarness.reloadProviders`), no restart: runs in progress keep the model
they started with, the next run uses the new definition, credentials stored by users stay. Not applied live, and said so
in the reply: an active provider that was removed (it keeps its old settings until another is chosen), a helper model
(`fast`) that is added or removed, and the `provider` of an agent, which are fixed at start. Changing the mode of a
provider that users have credentials for says so, and can remove those credentials when saving.

**Chat and CLI.** `/login provider:<name>` connects (the key is typed without echo and is not kept in the history),
`/login` lists the state, `/logout provider:<name>` removes the credential. `/model` warns at switch time when you have
no credential for the target provider, and its menu shows *connected*, *not connected* or *shared key* per provider.

**Settings layers.** A provider defined only in the project settings file, with a `baseUrl`, `headers`, any `${ENV}`
reference, `userAuth`, `oauth` or `allowGlobalFallback`, is used only after the trust prompt, which shows the URL and the
names of the variables it reads (it decides where a credential is sent). `clientSecret` is
`${ENV}` only. `--api-key`, `--base-url` and `--model` (CLI) or `jllm.apiKey`, `baseUrl`, `model` (web) drop the
provider's `userAuth`, so a user credential is never sent to an overridden URL.

## Storage, cost and safety

Credentials are kept in the token store (`tokenStore`), keyed by user and `provider:<name>`, with the OAuth tokens. With
several users set `JLLM_TOKEN_KEY` to encrypt them; the web application refuses to start otherwise. Keys are never
echoed, logged, listed or put in a chat.

Usage and cost of a chat belong to its owner, so with a user's own key they are that user's. The harness metrics hook
reports each model call with the id of the user it ran for: `modelCall(user, ...)`, `tokens(user, usage)` and
`credential(user, provider, kind)`, where `kind` is `user` (the caller's own credential) or `shared` (the shared OAuth
credential or the global key). `user` is `null` for a call with no user. The credential itself is never reported. See
[Observability](../enterprise/observability.md).

## Provider types

| Type | Header with a per-user key |
|---|---|
| `anthropic` | `x-api-key` |
| others (OpenAI-compatible, `openai`, Responses) | `Authorization: Bearer` |

Azure OpenAI (`api-key` header) and Google (project header) need their header in `headers`, and are not tested with
per-user credentials. Tested: `anthropic` and OpenAI-compatible endpoints.

## Things to know

- A different key per user means no shared prompt cache across users. Expected.
- Changing the mode of a live provider leaves the stored credentials of the old mode; remove them with `/logout` or by
  deleting the user.
- Removed: `fastModel` (use a provider with `"fast": true`) and the inline `model` of an agent (use `provider`). A
  settings file with either does not start.
- The web `jllm.provider` name is lowercased before the lookup.

**Admin: which variables can be referenced.** In the admin API a provider may reference only environment variables whose
name matches `jllm.admin.provider-env-allow` (comma separated, `*` wildcard; default `*_API_KEY,*_API_TOKEN,JLLM_PROVIDER_*`),
in the key, URL, headers and OAuth block. Other variables of the server (database password, signing keys) are refused
whether or not they exist. Headers that carry a credential (`authorization`, `cookie`, names containing `key`, `token`,
`secret`, `auth`) must be `${ENV}` references, and anything else is shown as `***`.

The same allowlist holds for every writer of the settings document, not only the provider screen: `PUT /api/admin/config/settings`
and `--import-config` refuse a `${NAME}` that does not match, anywhere in the document (providers, `restApis` and `mcpServers`
headers and URLs, agent prompts). The check is in `VirtualConfigProvider.putSettings`, so a new provider implementation
gets it by implementing `storeSettings`.

The default (`*_API_KEY,*_API_TOKEN,JLLM_PROVIDER_*`) also matches keys that belong to something else on the same host,
for instance `STRIPE_API_KEY`: an admin could send them to a URL of their choosing. **On a shared host set
`jllm.admin.provider-env-allow=JLLM_PROVIDER_*` (recommended)** and name the provider variables `JLLM_PROVIDER_<NAME>_KEY`.

**No caller.** In the CLI a model call with no user (no scope) uses the provider's global key. In a multi-user host (the
web) the same call is refused with the "connect your account" error: a thread hop that lost the caller fails instead of
using the shared key. A test (`CallerScopeHopsRuleTest`) fails when the harness adds a `submit`, `supplyAsync` or
`runAsync` that does not carry the caller.

**Test call.** `POST /api/oauth/provider:<name>/test` is limited to 5 calls per user and minute (429) and answers which
credential served it: `credential` is `user`, `shared`, `global` or `none`.
