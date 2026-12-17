# Plan: Guided setup app for jllm settings and plugins

## Goal

A guided, navigable setup app that lets a user configure jllm settings, plugins, roles, and users, then build their own personal jllm. It starts a small local HTTP server from Java and opens the default browser. The UI is Vue 3, loaded without a build step. The same wizard can also run as a CLI.

## Decisions

| Topic | Decision |
|---|---|
| Interface | Web (local HTTP server, default browser) and CLI wizard |
| Packaging | Separate program and jar, run alongside the CLI and web jars. Not built into them |
| Server | Java, embedded lightweight HTTP server (no framework in core) |
| UI | Vue 3 loaded as static files, no compile step, no Node toolchain |
| Start source | First screen offers 4 choices: 1) last wizard files, 2) `.jllm` directory (project `./.jllm` or `~/.jllm`, as `HarnessSettingsLoader` reads it), 3) SQL, 4) empty |
| Wizard storage | A directory tree in the web file-store layout (`webauth/`: `stored-settings.json` settings sink, `permissions/*.json` roles, `users/*.json` users, catalog inside the settings sink). CLI: only `.jllm/settings.json`. Written during the run. Kept after apply. Overwritten if a different start source is chosen, after a backup of the previous tree |
| Writes to jllm | Only at the end, after the review is confirmed. CLI: files. Web: files or SQL, depending on configuration |
| Web SQL | Web only: a final step can load everything into SQL after the files are written |
| Store | Chosen first in group 0. CLI proposes the current directory or `~/.jllm` |
| Hardening | One main security level chosen in group 0. It sets defaults only: roles can pick any sandbox kind. The review step warns on weaker choices and asks for explicit confirm |
| Auth mode | Password, OIDC, or both (`jllm.auth.mode`), chosen in group 0. Uniform for all users. It is a startup property, not a settings-sink value: the wizard writes it into the run command or the properties file. OIDC also needs `jllm.web.public-url`, issuer and client id, asked in group 0 |
| Sandbox cleanup | Sandbox idle time and backup retention are global Docker settings (`DockerSettings.cleanup`), set once in group 0. Code note: `RoleSandbox.Cleanup` can still override them per role (`over()`). The wizard never writes a role cleanup; the review step warns if a role already has one. Chat cache duration dropped (no such setting) |
| User expiry | Default set before roles. Each user can change it in group 6 |
| CLI image | Free text in the default role, pre-filled with the jllm default image |
| Catalog write | At apply, written via the same validation the admin API (`PUT /api/admin/sandbox/images`) applies — unique names, mode consistency, digest pinning, refusing to drop or re-mode an image a role still uses — which persists to the settings sink (`web.sandboxImages`). The wizard must reuse that validation logic, not just write the sink directly |
| Docker check | Runs per catalog entry, on add. Warns, does not block |
| Providers | Several model providers can be added in a loop; one is marked default |
| Docker image catalog | Web only. Own group before roles. Starts empty. Stored by the wizard in the file store |
| Plugin list | The user picks the plugin directory. Group 2 scans that folder and shows only plugins already installed |
| Roles (web) | Roles are created in a loop. APIs, MCP servers, and skills are not separate role fields in the code: APIs/MCP are reached through the same `tools` name-pattern list as any other tool, and skills are only global (admin-set) or per-user — there is no per-role skill list. Each role gets its own tool patterns, sandbox, spend limits (`cost-budget`), and rate/usage limits (`RoleLimits`) |
| Roles (CLI) | No real roles. A single role named `default` exists only so the wizard reuses the same role step |
| Spend limits | Web only, set per role. Two distinct mechanisms, both exposed in group 5: the dollar budget (`cost-budget` / `CostBudget`: limit, period, warn threshold, action) and the rate/usage limits (`RoleLimits`: requests/min, concurrent runs, sandbox minutes/day, etc.). Name them separately in the UI; "spend limits" alone is ambiguous |
| Users | Web only. After roles. Users are created with the uniform auth mode from group 0 |
| Loops | Re-entering a loop shows the current list with add, remove, and modify. Fields are prefilled |
| Run command | Last screen. Proposes the command to start web or CLI, composed from the choices made |
| Secrets | API/MCP OAuth tokens go through jllm's own `TokenStore`, never into plain settings files. Provider API keys are different: jllm only accepts `${ENV_VAR}` references for `apiKey` (`ProviderAdminApi`) and never stores the raw key itself; the wizard writes/shows the env-var reference and tells the user to export the real value outside jllm |
| Defaults | Quick start is for testing only; "hardened" routes to the securing guide |

## Setup groups

The wizard has nine groups. The main flow below shows the order. Each group has its own detail diagram further down; click a group in the main flow, or use the links in the table, to jump to it.

| Group | Name | Contents | Loop | Mode | Detail |
|---|---|---|---|---|---|
| 0 | Start | Start source, store target, interface, main security level, sandbox cleanup (idle time, backup retention), auth mode | None | Both | [Group 0](#group-0-start) |
| 1 | Model selection | Model providers, connection test, default | Add, remove, modify | Both | [Group 1](#group-1-model-selection) |
| 2 | Plugin list selection | Installed plugins from the local folder, global skills | Pick from list | Both | [Group 2](#group-2-plugin-list-selection) |
| 3 | API and MCP | Custom REST APIs (OpenAPI) and MCP servers, reachability test | Add, remove, modify | Both | [Group 3](#group-3-api-and-mcp) |
| 4 | Docker image catalog | Images allowed for docker roles, with mode and optional digest | Add, remove, modify | Web | [Group 4](#group-4-docker-image-catalog-web) |
| 5 | Roles | Web: role loop. CLI: single `default` role | Add, remove, modify (web) | Both | [Group 5 web](#group-5-roles-web) / [Group 5 CLI](#group-5-roles-cli) |
| 6 | Users | Admin and other users, roles assigned | Add, remove, modify | Web | [Group 6](#group-6-users-web) |
| 7 | Review and apply | Diff, validation, write wizard files, apply to target | Confirm or edit | Both | [Group 7](#group-7-review-and-apply) |
| 8 | Run command | Composed command to start web or CLI | Adjust choices | Both | [Group 8](#group-8-run-command) |

## Main flow

```mermaid
flowchart TD
    Start([jllm-setup command]) --> Boot[Start local HTTP server on free port]
    Boot --> Open[Open default browser at localhost]
    Open --> Source{"Start source"}
    Source -- "1) last wizard files" --> G0
    Source -- "2) ./jllm directory" --> G0
    Source -- "3) SQL" --> G0
    Source -- "4) empty" --> G0

    G0["Group 0: Start<br/>store, interface, security level"] --> G1["Group 1: Model selection<br/>loop"]
    G1 --> G2["Group 2: Plugin list<br/>and global skills"]
    G2 --> G3["Group 3: API and MCP<br/>loop"]
    G3 --> Mode{Web or CLI?}
    Mode -- web --> G4["Group 4: Docker image catalog<br/>loop"]
    Mode -- CLI --> G5C["Group 5: Role default<br/>single role"]
    G4 --> G5W["Group 5: Roles<br/>loop, with spend limits"]
    G5W --> G6["Group 6: Users<br/>loop"]
    G6 --> G7
    G5C --> G7

    G7["Group 7: Review and apply"] --> Confirm{Confirm?}
    Confirm -- edit --> G0
    Confirm -- apply --> Files[Write wizard storage, file sink format]
    Files --> Target{Target}
    Target -- "CLI, or web with files" --> WriteFiles[Keep file sink as the live settings, atomic write]
    Target -- "web with SQL" --> WriteSql[Load into SQL]
    WriteFiles --> Validate{Config validates?}
    WriteSql --> Validate
    Validate -- no --> G7
    Validate -- yes --> G8["Group 8: Run command"]
    G8 --> Done([Done])

    click G0 href "#group-0-start" "Open group 0 detail"
    click G1 href "#group-1-model-selection" "Open group 1 detail"
    click G2 href "#group-2-plugin-list-selection" "Open group 2 detail"
    click G3 href "#group-3-api-and-mcp" "Open group 3 detail"
    click G4 href "#group-4-docker-image-catalog-web" "Open group 4 detail"
    click G5W href "#group-5-roles-web" "Open group 5 web detail"
    click G5C href "#group-5-roles-cli" "Open group 5 CLI detail"
    click G6 href "#group-6-users-web" "Open group 6 detail"
    click G7 href "#group-7-review-and-apply" "Open group 7 detail"
    click G8 href "#group-8-run-command" "Open group 8 detail"
```

Click links may not work in every Markdown viewer. The table above always works.

## Group detail

### Group 0: Start

```mermaid
flowchart TD
    A["Start source: last wizard files, ./jllm, SQL, or empty"] --> S{Source}
    S -- ".jllm" --> P[Ask directory, default ./.jllm or ~/.jllm]
    S -- SQL --> Q[Ask JDBC URL and credentials, test connection]
    S -- "last wizard files" --> R[Load wizard files]
    S -- empty --> E0[Start empty]
    P --> T[Store target: where to apply at end]
    Q --> T
    R --> T
    E0 --> T
    T --> L[Interface: web or CLI]
    L --> M[Choose main security level]
    M --> CL[Sandbox cleanup: idle time and backup retention, global Docker settings]
    CL --> AM[Auth mode: password or OIDC, uniform for all users]
    AM --> N[Next: Group 1]
```

- Startup needs either the SQL connection details or the location of the `./jllm` directory to find existing settings.
- The CLI proposes the current directory or `~/.jllm` for the store.
- The store target decides where apply writes at the end.
- Choose one of Quick start, Standard, or Hardened. CLI offers Quick start and Standard only. Note: jllm's docs and code only define a two-point spectrum (quick-start defaults vs. hardened, plus an unrelated docker profile also called "standard"); this three-tier selector is a new UX layer the wizard introduces on top of existing settings, not an existing concept. Mapping: Quick start = `profile: standard`, Hardened = `profile: hardened` plus the securing-guide settings; Standard = Quick start with the review warnings on. The docker profile is the code value (`DockerSettings.profile`).
- Auth mode is asked here too: password, OIDC, or both. If OIDC or both, ask issuer, client id and public URL.
- The level sets global defaults. Each later setting can be overridden; only changed values are saved.

### Group 1: Model selection

```mermaid
flowchart TD
    A[Provider form<br/>Anthropic, OpenAI, Gemini, Ollama, LiteLLM] --> K{Key needed?}
    K -- yes --> S["Ask for the env var name, pre-filled; user exports the real key outside jllm (apiKey must be an ${ENV_VAR} reference, never a literal)"]
    K -- no --> T
    S --> T{Connection test ok?}
    T -- no --> A
    T -- yes --> L[Add to provider list]
    L --> M{Add another provider?}
    M -- yes --> A
    M -- no --> D{Exactly one default?}
    D -- no --> P[Choose default]
    P --> D
    D -- yes --> N[Next: Group 2]
```

- Each provider must pass its connection test before it is added. A failed test returns to the form.
- On re-entry: the provider list, with add, remove, and modify. Fields are prefilled.

### Group 2: Plugin list selection

```mermaid
flowchart TD
    A[Pick plugin directory] --> A2[Scan that folder] --> B[Show installed plugins as a list]
    B --> C[Select plugins to enable]
    C --> D[Add global skills]
    D --> E[Next: Group 3]
```

- The plugin directory is chosen by the user. The default is proposed from the start source.
- Only plugins already installed in that directory are shown. The wizard does not download plugins.
- Global skills apply to every role.

### Group 3: API and MCP

```mermaid
flowchart TD
    A{Add API or MCP server?} -- yes --> B[Enter OpenAPI URL or MCP server]
    B --> C{Reachable?}
    C -- no --> B
    C -- yes --> D{Add another?}
    D -- yes --> B
    D -- no --> E[Next: Group 4 or 5]
    A -- no --> E
```

- Each entry must pass a reachability test before it is added.
- On re-entry: the list, with add, remove, and modify. Fields are prefilled.

### Group 4: Docker image catalog (web)

```mermaid
flowchart TD
    A[Catalog starts empty] --> C{Add image?}
    C -- yes --> D[Name, image reference, optional digest, mode: isolated or exposed]
    D --> E{Docker host check}
    E -- "daemon or image not reachable" --> W[Warn, do not block]
    E -- ok --> F[Add entry]
    W --> F
    F --> C
    C -- no --> G[Save catalog to file store]
    G --> H[Next: Group 5]
```

- The catalog starts empty. The wizard writes it to the file store.
- Roles pick images only from this catalog. There is no free-text image on web.
- The docker check warns and does not block.
- On re-entry: the list, with add, remove, and modify. Fields are prefilled.

### Group 5: Roles (web)

```mermaid
flowchart TD
    A[Create or modify role] --> B[Tools: allow, ask, deny]
    B --> C[APIs and MCP from Group 3]
    C --> D[Global skills, read-only here; per-user skills are not part of role setup]
    D --> E[Sandbox kind: none, shared-local, docker-isolated, docker-open]
    E --> F[Scope and network, if the kind allows]
    F --> G[Images from Group 4 catalog only]
    G --> H[Spend limits: cost budget and rate/usage limits]
    H --> I{Add, modify, or remove another role?}
    I -- add or modify --> A
    I -- done --> J[Next: Group 6]
```

- Spend limits are set here, per role. Sandbox idle time and backup retention are not set here — they are global Docker settings from group 0.
- On re-entry: the list of roles, with add, remove, and modify. Fields are prefilled.

### Group 5: Roles (CLI)

```mermaid
flowchart TD
    A[Single role: default] --> B[Tool patterns, covering APIs and MCP servers from Group 3; global skills only]
    B --> C[Global sandbox settings]
    C --> IM[Free-text image, pre-filled with the jllm default image]
    IM --> D[Next: Group 7]
```

- `default` is only a handle so the wizard reuses the role step. It is not a runtime role.
- No loop, no spend limits, no image catalog.

### Group 6: Users (web)

- Placement is after roles.
- The auth mode (password or OIDC) was chosen in group 0 and applies to every user here.
- Each user gets a name, a role from group 5, and an expiry. The expiry default was set before roles; the user can change it here.
- Password accounts: the wizard requires a password per user. Leaving it empty is refused, because a `null` password means jllm's default password (`User.password`, `PasswordHasher#defaultPassword`).
- OIDC: users are provisioned at sign-in. The list shows the users known to jllm.

### Group 7: Review and apply

```mermaid
flowchart TD
    A[Diff of draft vs current config, per group] --> B{Setting weaker than level?}
    B -- yes --> C[Explicit confirm for that setting]
    C --> D{Confirm all?}
    B -- no --> D
    D -- no --> E[Back to a group to edit]
    D -- yes --> F[Write wizard storage, file sink format]
    F --> G[Apply to target: files, or SQL on web]
    G --> H{Validates?}
    H -- no --> A
    H -- yes --> I[Next: Group 8]
```

- The wizard storage is written first, in jllm's file sink format. It is kept for the next run.
- Apply writes jllm's settings: to files for CLI, and to files or SQL for web, depending on the store target.
- Writes are atomic, and the existing config is backed up first.

### Group 8: Run command

```mermaid
flowchart TD
    A[Choose solution: web, CLI, or a combo] --> B[Check flags, one per box]
    B --> C[Fill values: text or number fields]
    C --> D[Compose command from the choices]
    D --> E[Show command, copy to clipboard]
    E --> F{Run now?}
    F -- no --> G[Done]
    F -- yes --> H[Start chosen solution]
```

- The command is built only from the choices made in the wizard.
- A combo lets one command start several solutions, such as web and CLI together.
- Flags are checkboxes. Values such as ports and cache durations are text or number fields.

## Navigation requirements

- Every group and step is reachable from a sidebar. Each shows done, warning, or pending.
- Back and next on every step. Moving back never discards entered values.
- Each change saves to the draft immediately, so closing the browser keeps the work.
- Nothing touches the real config until review is confirmed.
- Reopening the app offers to resume an existing draft or start over.
- Loop groups, on re-entry: show the current list. Each item can be added, removed, or modified, with prefilled fields.

## Security requirements

- Server binds to `127.0.0.1` only. Not reachable from the network.
- Per-launch random token required on every API call, to block other local pages from using the server.
- No secret values returned by any API. Keys are write-only from the UI.
- Writes are atomic (temp file, then rename). Existing config is backed up before overwrite.
- Hardened mode links to the securing guide and applies its settings.
- Images are chosen only from the image catalog (group 4) on web. No free-text image names.
- SQL connection details used at startup are not written to the wizard files in clear text.

## Scope

In scope:
- Start source choice (last wizard files, `./jllm`, SQL, empty) and store target
- Main security level with overrides
- Global sandbox cleanup (idle time, backup retention)
- Model provider loop with default selection
- Plugin directory chosen by the user, plugin list from that folder, and global skills
- API and MCP loop with reachability test
- Docker image catalog (web), starting empty
- Role loop (web) and single default role (CLI), with per-role tool patterns (covering APIs/MCP), sandbox kind, and spend limits. Images differ by mode: web picks from the group 4 catalog only, CLI uses a free-text field
- Auth mode (password or OIDC) in group 0
- User expiry default set before roles, changeable per user in group 6
- Users (web), after roles
- Review, write wizard files, apply to files or SQL, and draft resume
- Run command composed from choices

Out of scope for v1:
- Editing flows (workflow editor)
- Multi-user administration beyond the setup
- Remote (non-localhost) access
- Plugin marketplace or publishing
- Downloading plugins

## Architecture

```
jllm-setup.jar (separate program, runs alongside the cli and web jars)
  └─ SetupServer (Java HTTP, binds 127.0.0.1, random free port)
       ├─ /api/...        JSON endpoints per group: read, save draft, test, apply
       ├─ /static/...     Vue 3 files, served as-is
       └─ DraftStore      wizard storage = file settings sink format, kept between runs
  └─ BrowserLauncher      opens default browser at the server URL
```

Difficulties found by checking the plan against the code, and how each is handled:

- **Module placement:** resolved. Separate module and jar, `jllm-setup`.
  - Publishing: the root `pom.xml` publishes every new module to Central unless it is listed in `excludeArtifacts`. Add `jllm-setup` to the DENY list in Phase 1.
- **Catalog write:** resolved. Use `ImageSettings.put(json, inUse)` from `jllm-web-commons` (public, validates names, modes, digests, and in-use images). It needs a sink and the role list, so the wizard depends on `jllm-web-commons`. No running server is needed.
- **Roles and users are not in the settings sink.** They are in `FileRoleRepository` and `FileUserRepository` under `webauth/permissions` and `webauth/users`. Apply writes through those classes. The wizard storage is therefore a tree, not one file.
- **Auth mode is a startup property** (`jllm.auth.mode`: password, oidc, or both). It is not a sink value. Written into the run command.
- **CLI config path:** the CLI reads `.jllm/settings.json` (project or `~/.jllm`). Start source 2 uses `.jllm`, not `./jllm`.
- **Provider connection test:** `ProviderAdminApi.test(name)` needs a stored provider and the live harness, and the env var must be set in the process. The wizard needs its own probe on the draft provider. If the env var is missing, it shows the `export` command and a retry. No bypass.
- **API and MCP reachability test:** no standalone endpoint exists. Define it as: OpenAPI URL returns 2xx and parses; MCP server completes `initialize`. OAuth MCP entries are added and marked "sign in at first run" (`TokenStore` login is not part of v1).
- **Cleanup is global, not enforced in code** for roles (`RoleSandbox.Cleanup.over`). The wizard never writes role cleanup; the review step warns.
- **Users default password:** a null password means jllm's default. The wizard refuses empty passwords.
- **Hardened wording:** group 0 says "links to the guide", the level table says "applies its settings". Resolved: it applies the settings and links the guide.
- **Level vs roles, Docker check timing, CLI image, user expiry:** resolved as stated above.
- **Vue:** vendor `vue.global.prod.js` as a static file. No CDN, so it works offline.

## Phases

| Phase | Deliverable | Exit check |
|---|---|---|
| 0. Confirm open decisions | Module placement, role-vs-level rule, docker check trigger, catalog read path, storage layout, auth-mode placement | Written in this file (done: see "Difficulties found") |
| 1. Server skeleton | `jllm-setup` module added to `pom.xml` modules and to the Central `excludeArtifacts` DENY list. Java server, token check, static serving, browser launch | App opens a blank page on localhost; Central config excludes `jllm-setup` |
| 2. Draft and start source | Four start sources, wizard file format, draft save and reload | Draft survives restart; overwrite warning on source change |
| 3. Groups 0 to 3 | Start, provider loop, plugin list, API and MCP loop, all with re-entry | Two providers and one MCP server added; re-entry shows them prefilled |
| 4. Group 4 | Docker image catalog (web), empty start, docker check warning | Catalog saved with one entry; no free-text image |
| 5. Groups 5 and 6 | Role loop (web), CLI default role, spend limits, users | Two roles with different sandbox kinds saved; CLI shows only `default` |
| 6. Groups 7 and 8 | Review diff, weaker-setting flags, wizard files, apply to file or SQL, run command | Config applied and validated; command composed and shown |
| 7. Polish | Sidebar status, resume prompt, done screen | Full run-through with no console errors |

## Testing

- Java unit tests for the draft store, wizard file format, atomic write, and config validation. Follow the existing `src/test/java` layout.
- API tests for token enforcement and secret redaction.
- Test that the four start sources load correctly, and that choosing a different source overwrites the wizard files.
- Test that web role creation offers only catalog images.
- Test that CLI never shows the role loop, users, spend limits, or the image catalog.
- Test that the run command contains only flags and values chosen in the wizard.
- Manual browser run-through of the full path, both quick start and hardened.
- Check that no secret appears in any wizard file or jllm settings file after a run.

## Risks

| Risk | Mitigation |
|---|---|
| Local page or other process calls the API | Random per-launch token, localhost bind only |
| Secrets leak into settings or wizard files | Provider keys: wizard never accepts or writes a literal value, only an `${ENV_VAR}` reference. API/MCP tokens: go through `TokenStore`, not plain settings. Redaction test on both |
| User applies an insecure quick start config | Warning on review step; hardened path documented |
| A role is set weaker than the main level | Not blocked at the role step (resolved: level sets defaults only, roles can pick any sandbox kind). Flagged and requires explicit confirm at the review step (group 7) instead |
| Global and per-role settings conflict | Global settings (Docker profile default, `allowInsecure`, remote host) set only by group 0. The wizard never writes role-level overrides. Code note: `RoleSandbox.Cleanup` can override cleanup per role, so the review step checks for it |
| Wizard writes roles or users with invalid data, or a default password | Write roles and users through `FileRoleRepository` and `FileUserRepository`, which validate. Refuse empty passwords (see group 6) |
| Two stores drift during apply (settings, roles, users, catalog) | Apply writes to a temp tree, validates it by loading it through the real file stores, then swaps. The previous tree is backed up |
| Wizard file overwritten by a different start source | Warn before overwriting; keep a backup of the previous file |
| Wizard files and jllm files get out of step | Apply always rewrites jllm files from the wizard files; no hand edits in between |
| Vue without build step gets hard to maintain | Keep components small, one file per step, no bundler features |
| Browser not available (headless or SSH) | Print the URL to stdout and allow the user to open it |

## Next step

All open points are resolved. Start Phase 1 in the new `jllm-setup` module.
