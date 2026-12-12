# Settings hierarchy

Where each setting comes from, which layer wins, and who writes it. The CLI and the web app share one merge
(`HarnessSettingsLoader.loadLayered`); they differ in which layers exist and in who may write them.

## The merge (both front ends)

Layers are merged in order of precedence, the last one wins:

| Rule | Behaviour |
|---|---|
| Objects | merged per key |
| Everything else, arrays included | replaced whole by the later layer |
| `permissions.deny` | union of every layer: a later layer can only add denials |
| Layer root not a JSON object | layer ignored, with a warning |
| `fastModel`, inline agent `model` | refused (removed keys) |
| `${ENV_VAR}` in any string | expanded after the merge, with the process environment; an unset variable is an error |
| Unknown key | skipped with a warning (a mistyped price key fails instead) |

Layer kinds (`SettingsLayer.Kind`, lowest to highest): `GLOBAL`, `PROJECT`, `EXPLICIT`, `STORED`.

## CLI

```mermaid
flowchart TB
    D["Built-in defaults<br/>(HarnessSettings.empty, HarnessConfig.defaults)"]
    G["GLOBAL: ~/.jllm/settings.json<br/>(jllm.home overrides ~)"]
    P["PROJECT: &lt;workdir&gt;/.jllm/settings.json<br/>read only after the folder is trusted"]
    T{"ProjectTrustFilter"}
    E["EXPLICIT: --settings FILE"]
    F["CLI flags<br/>SettingsOverrides.applyToSettings"]
    R["Effective HarnessSettings"]
    SK["/price: FileSettingsSink on the global file"]

    D --> G --> T
    P --> T
    T -->|"trusted parts only"| E --> F --> R
    SK -.->|"writes section 'providers' into the GLOBAL file; onChange reloads the running providers"| G
```

The CLI has no `STORED` layer: its `FileSettingsSink` is the global file itself. `FileSettingsSource` returns the
layers `GLOBAL`, `PROJECT`, `EXPLICIT` in that order (a project file passed as `--settings` counts as `EXPLICIT`).
Before the folder is trusted only the user layers (global, `--settings`) are read; they decide `trustedProjects`
and the folder prompt.

### Project layer: trust filter

The project file is shared and untrusted. After the merge, `ProjectTrustFilter` removes what only the project defines
and the user did not approve (asked once, answer kept in the folder trust record; with no one to ask, dropped):

- stdio MCP servers and stop hooks (they run a command);
- providers that could send a secret elsewhere (`baseUrl`, `headers`, `${ENV}`, `userAuth`, `oauth`,
  `allowGlobalFallback`), and REST APIs with `oauth`;
- `${ENV}` references outside the user's `whitelistedEnvVars` (secrets never pass) or not approved per folder;
- `tokenStore` (user layers and `--settings` only); a literal OAuth client secret is an error;
- loosening keys, applied only once approved per folder: `permissions.allow`, `permissions.ask`, `sandbox.*`,
  `output.taintGating`, `output.taintDocuments`, `output.sanitize`, `web.*`, `whitelistedEnvVars`,
  `toolsWhitelistedEnvVars`, project `SYSTEM.md`. Tightening applies silently.

A definition that another (user) layer also holds counts as the user's own and is kept.

### CLI flags

Applied after the merge, so they win over every file: `--context-tokens`, `--context-strategy`, `--small-model`,
`--sandbox` (`none` needs `--mode auto`), `--docker-image`, `--sandbox-scope`, `--sandbox-profile`,
`--external-links`, `--docker-remote`, `--docker-remote-host`, `--plugins.<id>.enabled`. `--max-turns`,
`--max-tokens`, `--search-api-key` (else `BRAVE_API_KEY`) apply to the `HarnessConfig`.

## Web

```mermaid
flowchart TB
    D["Built-in defaults"]
    G["GLOBAL: settings document<br/>jllm.store=sql: SqlSettingsSource 'sql:global'<br/>jllm.store=file: &lt;config-dir&gt;/settings.json"]
    X["PROJECT layers dropped (no project folder)"]
    S["STORED: SettingsSink sections (not 'web.*')<br/>sql: table settings_section<br/>file: &lt;webauth-dir&gt;/stored-settings.json"]
    H["HarnessFactory post-steps<br/>no stdio MCP, externalLinks=none,<br/>instructionFiles cleared, agents merged"]
    Pr["jllm.* properties / env<br/>(application.properties, JllmProperties)"]
    R["Effective HarnessSettings"]
    W["web.* sections: roleMapping, dockerHosts, sandboxImages<br/>host-only, never in the harness layer"]

    D --> G --> S --> H --> Pr --> R
    X -.-> G
    S -.- W
```

- `HarnessFactory` builds the source `virtualOnly(provider.settings())`, then `sink.over(...)` appends the `STORED`
  layer, and loads it with no project directory and no prompt. Every layer also passes `PathSettings.check`
  (a settings document may not name a file).
- The web accepts only a `VirtualConfigProvider` (`SqlConfigProvider` or `RemoteFileConfigProvider`); a
  `PROJECT` layer is dropped.
- `STORED` is trusted like `GLOBAL` and wins over it. The sink replaces a section whole (`put`); the merge across
  layers still applies on read.
- Properties are applied after the merge: `jllm.context-tokens`, `jllm.context-strategy`, `jllm.small-model`,
  `jllm.docker-scope`, `jllm.docker-profile`, `jllm.docker-remote*`, `jllm.plugins.*`, `jllm.max-turns`,
  `jllm.max-tokens`, `jllm.search-api-key` (else `BRAVE_API_KEY`). `jllm.sandbox` is ignored (the sandbox is set per
  role).
- `web.*` sections are stored and read like any other but excluded from the `STORED` layer.

### Stores

| | File store (`jllm.store=file`) | SQL store (`jllm.store=sql`) |
|---|---|---|
| Global document | `<jllm.config-dir>/settings.json` (`RemoteFileConfigProvider`) | `SqlConfigProvider` / `SqlSettingsSource`, origin `sql:global` |
| Sink (`STORED`) | `FileSettingsSink`, `<jllm.webauth-dir>/stored-settings.json`, atomic temp file + move, lock per file; one node | `SqlSettingsSink`, table `settings_section(name, doc)`, one row per section, one statement per write |
| Section size cap | 1 MiB | 1 MiB |
| Snapshot | in memory; the written section is swapped atomically, then `onChange` listeners run | same; another node sees a write at its `reload()`: at once with `jllm.cluster=redis` (settings signal), else at its next poll |

### Who writes which layer

| Writer | Writes | Layer |
|---|---|---|
| Admin UI providers (`ProviderAdminApi`, via `StoredProviders`) | `providers`, `defaultProvider` | `STORED` (sink) |
| Admin UI role mapping, docker hosts, sandbox images | `web.roleMapping`, `web.dockerHosts`, `web.sandboxImages` | sink, host-only |
| Admin UI settings document (`ConfigAdminApi.putSettings`) | `providers`, `defaultProvider`, `execution`, `loop` to the sink, the rest to the global document; all or nothing | `STORED` + `GLOBAL` |
| Admin UI limits (`ConfigAdminApi.putLimits`, via `StoredLimits`) | `execution.*`, `loop.turnExtension` | `STORED` (sink) |
| One-time import (`--import-config <dir>`, `ConfigImporter`) | `providers`, `defaultProvider` to the sink; the rest of `settings.json` to the global document; instructions, agents, skills to their stores | `STORED` + `GLOBAL` |
| Operator | `jllm.*` properties and environment | top, read-only at runtime |

`StoredProviders` reads the stored section, else the global document's value as the initial value. The first write of
`providers` (always the whole list) moves it into the sink. A provider change reloads the running providers
(`AgentHarness.reloadProviders`); runs in progress keep their client.

`StoredLimits` does the same for `execution` and `loop`, whole sections: the effective section is the stored one merged
per key over the global document's (as the harness merges the `STORED` layer), and a write stores the whole new
effective section. A key the global document sets and the admin cleared is stored as `null`, so the merge drops it and
the default applies. The run-time limits (`GlobalLimits`) read the same merge at each run.

`PUT` of the whole settings document checks everything first, then writes the global document and the sink sections;
if a write fails, the old document and the old sections are put back before the error is returned.

## Provider selection

```mermaid
flowchart TD
    A{"Explicit provider?<br/>CLI --provider<br/>web jllm.provider (lowercased)"} -->|yes| U["use it"]
    A -->|no| B{"defaultProvider in the<br/>merged settings?<br/>(web: stored section wins over global)"}
    B -->|yes| U
    B -->|no| C{"CLI only: one provider configured,<br/>or several and a terminal to ask?"}
    C -->|"one: that one; several: chooser"| U
    C -->|no| V{"CLI only: --base-url given?"}
    V -->|yes| CU["session-only 'custom' entry"]
    V -->|no| E["Error: no provider configured<br/>CLI: exit 64, use --provider or set defaultProvider<br/>web: chats fail, the app still starts"]
    U --> K{"Name known?"}
    K -->|no| X["Startup fails<br/>(CLI --provider with --base-url or --model: session entry instead)"]
    K -->|yes| O{"--model / --base-url / --api-key<br/>(web: jllm.model, base-url, api-key)?"}
    O -->|yes| S["session-only 'custom' entry,<br/>never written to settings"]
    O -->|no| P["provider as defined in settings"]
```

- There is no implicit `anthropic`. `--model` or `--api-key` alone never invent a provider: they apply to the one
  resolved above, else the run fails with the no-provider error. Only `--base-url` can define one.
- An unknown `defaultProvider` always fails the start (CLI and web); an unknown `--provider` fails unless
  `--base-url` or `--model` defines a session entry. On the web, overrides without any provider fail the harness build.
- Web: `PUT /api/admin/providers/_default` validates the name (404 if unknown), stores it and applies it to the
  running server through `AgentHarness.reloadProviders(providers, defaultProvider)`. The active model follows the
  default while it is the default, or while there is no model at all (a server started without providers): a changed
  default, and a first provider made default on a server that started with none, apply to the next run without a
  restart. A model chosen apart from the default (`jllm.provider`) stays. `restartRequired` is true only when the
  answer lists notices (a helper model added or removed). Deleting the default provider also clears the default, so
  the stored settings never name a missing default (which would stop the next start).

## Secrets

```mermaid
flowchart LR
    A["Provider apiKey,<br/>oauth.clientSecret, secret headers"] -->|"must be ${ENV_VAR}"| X["expanded from the process<br/>environment at load"]
    U["User credentials, OIDC client secret,<br/>docker host trustStorePassword"] -->|"env:NAME"| Y["read from the environment<br/>where used"]
    L["jllm.litellm.master-key"] -->|"${ENV_VAR}, own allowlist"| Z["jllm.litellm.master-key-env-allow<br/>(default LITELLM_MASTER_KEY)"]
    X --> AL{"web admin write:<br/>name matches<br/>jllm.admin.provider-env-allow?"}
    AL -->|no| R["refused (EnvReferences.check)"]
    AL -->|yes| OK["stored"]
```

- No secret is stored as a plain value: stored secret fields hold references. The web admin refuses a literal
  `apiKey`, `oauth.clientSecret` or secret header.
- `jllm.admin.provider-env-allow` (default `*_API_KEY`, `*_API_TOKEN`, `JLLM_PROVIDER_*`; `*` wildcard) limits which
  variables an admin-written document may reference. The check ignores whether the variable exists. Prefer
  `JLLM_PROVIDER_*` on a shared host.
- The LiteLLM master key (`jllm.litellm.master-key`) must be a `${ENV_VAR}` reference to a set variable matching
  `jllm.litellm.master-key-env-allow` (default `LITELLM_MASTER_KEY`). If that name also matches
  `jllm.admin.provider-env-allow` the server refuses to start, so no provider can use the key.
- CLI project files: variables outside `whitelistedEnvVars` are removed unless approved per folder.
- Without `JLLM_TOKEN_KEY`, user OAuth tokens are stored in clear text, tolerated only on a loopback-only server.

## Main sections: layer and where edited

| Section | CLI layer / editor | Web layer / editor |
|---|---|---|
| `providers`, `defaultProvider` | global file by hand; `/price` writes `providers` there; project file (trust filtered) | `STORED`; admin Providers tab, importer |
| `permissions` (`deny` is a union) | any file | global document; import |
| `sandbox`, `docker*` | files, then `--sandbox*` / `--docker-*` flags | global document; `jllm.docker-*` properties; per role in admin |
| `mcpServers`, REST APIs | files (stdio servers and hooks need trust) | global document; stdio MCP dropped |
| `agents`, `skills`, instructions | files | stores (agent, skill, instruction repositories); importer |
| `execution`, `loop` | files | `STORED` over the global document; admin limits (users may override) |
| `context`, `smallModel`, `maxTokens` | files, then `--context-*`, `--small-model` | global document, then `jllm.context-*`, `jllm.small-model` |
| `plugins` | files, `--plugins.<id>.enabled` | global document, `jllm.plugins.*` |
| `tokenStore`, `trustedProjects` | user layers and `--settings` only | global document |
| `web.roleMapping`, `web.dockerHosts`, `web.sandboxImages` | n/a | sink, host-only; admin UI |
| Model limits and budgets | n/a | LiteLLM, by role (see [per-role limits](../enterprise/role-limits.md)) |

## Caveats

- Several nodes: with `jllm.cluster=redis` a write on one node is signalled (`ClusterSettings`), every other node calls
  `reload()` and its `onChange` listeners run there: the kill switches, the disabled users, the maintenance mode, the
  snapshot store and the running providers follow on every node. Provider writes take the cluster lease
  `settings:providers` and start from a fresh `reload()`, so two nodes never overwrite each other's change. While
  Redis is down a write is stored but reaches the other nodes only by their poll (`jllm.maintenance.poll-seconds`).
- With `jllm.cluster=memory` nothing is signalled: several nodes on one SQL store see a change only at their poll, the
  provider admin reloads the running providers of the node that handled the request only, and `providers` is one
  whole-list section, so the last writer wins.
- The CLI sink and the global layer are the same file: a `providers` section written by `/price` is the global value.
