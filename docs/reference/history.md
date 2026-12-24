# History

## 1. First version
The harness began as an embedded component of a host application. Its design is a conceptual Java port of the
Python course *"building a coding agent from scratch"* (decodingai): agent loop, context management, permissions,
sandbox, sub-agents and memory.

Instead of relying on a framework's model integration, the harness got its own `ModelClient` interface with two
implementations: Anthropic, and OpenAI-compatible (OpenAI, Qwen, llama.cpp, and vLLM/Ollama through the base URL).
The provider was pluggable from the start.

The first build contained:
- A ReAct loop running until a final stop reason, with handling for `refusal`, `max_tokens` and `pause_turn`.
- Tool selection in two passes (group shortlist, then dependency order) and a `request_tool_group` tool.
- A permission gate (`PermissionGate`, `PermissionMode`, `ToolKind`) and an approval service.
- Built-in tools: files (read, write, edit, glob, grep, confined to a working directory), shell, web search and web
  fetch.
- A `SandboxExecutor` interface with a local-directory backend and a Docker backend.
- Three-tier compaction: clear old tool results, then summarize with the model, then a context rewrite the user
  must approve.
- Sub-agent fan-out (`task`), persisted sessions and sub-agent run logs, a streaming event sink, and cancel through
  `CancelToken` (stops the HTTP call, backoff and tools).
- Metrics, and a usage and cost meter.
- Anthropic features: prompt caching, thinking, citations, `tool_choice`, and switching off parallel tool use.

At first everything was verified only against scripted fake models and fake HTTP servers. The first live run used
llama.cpp with Qwen (128k context). It confirmed tool calls, approvals, bypass mode and cache-read counting. It also
exposed Docker mount-path bugs and showed that a remote Docker daemon cannot mount the local working directory. As
a result the Docker sandbox falls back to the local one when Docker is missing or remote.

From the start the main design constraint was prompt-cache stability: the system prompt, tool list and message
prefix must stay byte-identical between turns and across compaction. `CacheBoundaryTest` and
`CacheUsageBoundaryTest` enforce this.

## 2. Standalone library
The harness moved into its own module, `jllm-harness`, package `org.kendar.llm.harness`, to become a
general-purpose library:
- **No framework:** Spring, JPA and Micrometer were removed, and `FrameworkFreeTest` bans them. Remaining
  dependencies are Jackson, the JDK `HttpClient` and jsoup.
- **Facade:** `AgentHarness.builder()` takes a model client, extra tools, session store, approval policy, sandbox,
  metrics, config and a system-prompt addendum.
- **Interfaces for host-specific parts:** `ChatSessionStore` (in-memory by default), `ToolApprovalPolicy` (based
  on `ToolKind` by default), `HarnessMetrics` (no-op by default). A plain `HarnessConfig` record holds the
  configuration.
- **Tools:** file, shell and web tools are registered by default; anything else is passed in by the host. The
  registry rejects duplicate names and sorts tools by group, then name, so the order the host passes them in does
  not matter. This keeps the cache prefix stable.
- **Prompt:** a generic base system prompt; host-specific policy goes in the addendum.
- No backward compatibility with older sessions.

It then got a standalone CLI (`Main`), slash commands, and a set of extension points:
- A JSON settings file with environment-variable expansion; a missing variable stops startup with its name.
- An MCP client over HTTP: remote tools are named `mcp__<server>__<tool>` and grouped by server.
- Tools generated from OpenAPI specs (swagger-parser), limited to an `allowedPaths` allowlist.
- Hooks (`PRE_TOOL`, `POST_TOOL`, `USER_PROMPT`, `STOP`, `PRE_COMPACT`; `PRE_COMPACT` no longer exists) that can allow, deny, change the input or
  add context.
- A plugin interface (`HarnessPlugin`) that can register tools, hooks, commands, skills and agents.
- Skills: names and descriptions go in the system prompt, the body is loaded on demand. `KENDAR.md` instruction
  files are loaded in a fixed order.
- Agent types: built-in `general`, `explore` and `plan`, plus custom definitions.
- MCP and API sources can be enabled, disabled and health-checked at runtime through numbered menus (`/tools`,
  `/mcp`, `/apis`), usable from any front end.

## 3. Modes, sandboxing, compaction rewrite
- **Modes** `plan`, `edit` and `auto`, each with a permission matrix:

  | Mode | Working directory | Approvals |
  |---|---|---|
  | `plan` | read-only | writes outside the scratch directory are denied |
  | `edit` | writable | file edits auto-approved, shell asks |
  | `auto` | writable | nothing asks; deny rules still apply |

  The mode is stated in a per-turn note, so switching mode does not break the cache. `/mode` opens a menu, and
  `BYPASS` was renamed `AUTO`.
- **CLI sandbox rooted at the current directory** (`CwdSandboxExecutor`, now `CwdLayout`), which rejects `..` and symlink escapes.
- **A scratch directory** per chat and agent (`<root>/<chatId>/<agentId>`), writable in every mode.
- **Compaction rewritten in the opencode style:**
  - It triggers at the context window minus the larger of 15% and 16k tokens.
  - If the provider rejects a request as too long, it compacts and retries once.
  - The summary uses a fixed template (Objective, Requirements, Decisions, Work State, Next Move, Relevant Files,
    Important Context) and keeps the most recent user messages verbatim.
  - Later compactions update the existing summary; input too large to summarize is shortened step by step.
- **A fast model role** (`ModelRole.FAST`) with a `ToolClassifier` that approves or blocks tool calls in auto mode.
  If the classifier fails, the harness asks the user.
- Context and sandbox sections in the settings file, and a `--context-tokens` CLI flag.
- All prompts moved out of the code into resource files (`prompts/*.md`).

Sub-agents, until then always read-only, became full agents:
- A sub-agent takes the parent's mode and can never be less restricted. A `readOnly` flag per agent type keeps
  `explore` and `plan` read-only.
- Approval requests from sub-agents are sent to the user one dialog at a time per chat, labelled with the agent's
  name.
- "Allow for this chat" grants are shared by the parent and all its sub-agents. They are not added to the model's
  context, so the cache is unaffected.
- Writable sub-agents run one after another in `edit` and `auto` mode to avoid concurrent edits to the same file.

Sessions and sub-agent histories can be stored as files under `.jllm/history`, and IDs are v7 UUIDs.

## 4. Mnemonic context and small models
A second context strategy was added, modelled on mnemonic-proxy:
- **`ContextStrategy` interface:** compaction moved behind it unchanged and stays the default. The strategy is
  chosen in settings, with `--context-strategy`, or in code through a factory.
- **Mnemonic strategy:**
  - The stored log is never rewritten. Each request is rebuilt from the log, saved mask decisions and segment
    boundaries, and comes out byte-identical every time.
  - Old tool results, tool inputs and thinking blocks are replaced in batches by one-line receipts with recall IDs.
    Batches only advance forward and fire when usage crosses set limits, so the cache is invalidated rarely.
  - When the window fills, a segment switch writes handoff notes. The new prompt holds the first request, the
    notes, an index of recall IDs and the recent messages.
  - A `history_recall` tool searches masked content by keyword (BM25 index in pure Java, identifier splitting, rank
    fusion). Its scope can be limited to one sub-agent run, because `task` results now carry a `runId`.
  - A guard blocks writing a receipt marker into a real file.
  - `/compact` first did nothing under this strategy; it now masks everything maskable before the latest turn.
  - Not implemented: llama-server slot per agent and checkpoint alignment.

Then came tuning against real small models such as Haiku:
- System-prompt changes.
- Recovery of a `write_file` cut off mid-output: the part already received is kept in the scratch directory so the
  model can finish it (`PartialWrite`, `PartialToolCall`).
- A `small-model.md` prompt addendum, switched on with `--small-model` or the `smallModel` setting. It gives
  concrete, checkable rules: file list first, one file per response, edit rather than rewrite, no placeholders.
- A full documentation set in `docs/`: FLOW, CACHES, EXTENDING, INTERNALS, MCP, SKILLS, TOOLS, USAGE.

## 5. Front ends and documentation split
The command line moved out of the library into its own module, `jllm-cli` (shaded runnable jar), and a browser front
end, `jllm-web`, was added: Spring Boot REST + SSE over the same `AgentHarness`, with a Vue 3 chat UI. Both use the
same sandbox, file-history stores and slash commands. Documentation followed: a short root README, one README per
module, and `docs/` as the harness reference.

## 6. Resilience and the scope strategy
Reading how other Java harnesses (AgentScope, Solon AI, jOpenAgent, ADK) handle long sessions produced a short list of
gaps that fit the small-footprint design:

- **Provider fallback.** `order` on a provider chains fallbacks; retry stays per provider (`maxRetries`).
- **Tracing hooks.** `POST_LLM` and `POST_TOOL` carry duration and token usage; an OpenTelemetry adapter is a plugin,
  not a dependency.
- **State store.** Tool grants are saved next to the chat history instead of living only in memory. Plan state needed
  nothing new: the mode is already in the session and plan files are in the scratch directory.
- **`scope` context strategy.** A whole-request budget, tool results offloaded to disk with a head and tail preview, a
  fixed trim order (offload, clear, summarize), a pinned first user message, and a `todo_write` / `todo_read` task
  list that lives outside the transcript and is appended to the latest user message when it changes.

Left out on purpose: a filesystem abstraction behind the file tools, per-call user and session identity,
distributed state, multi-tenancy, sandbox snapshots.

## 7. Restoring chats

Chats lived in memory; only a write-only copy of the log went to disk, so a restart lost every chat and left the
mnemonic and state files orphaned. `FileChatSessionStore` replaced the mirror: a `session.json` row per chat, the log
read back lazily, append-only writes while the log grows. Because the context state was already keyed by chat and agent
id, restoring the row and the log restores the context too, and the next request is the same as without the restart.
Decisions: the chat id is always shown and the user chooses (startup question or menu, `--resume`), never a silent
restore; chats are kept until deleted (`/chats delete|clean`, optional `chatRetentionLimit`); enumeration is a directory
scan, no index; one process per history root (lock file); an interrupted tool call is closed with a synthetic result.
No backward compatibility with the old `messages.jsonl`-only layout. The web UI shows the id, offers to continue the
remembered chat and marks an interrupted run. Shell commands that add no information (`mkdir`, `rm`, `cd`, ...) are
replaced in the context by a stub after their turn, in batches because the rewrite is a cache miss; the originals
stay in the log as `ignore` reference lines. The qualifier asks the cheap model at temperature 0, with the command
only. Not done on purpose: restoring the last `/model`.

## 8. Cleanup and comparison

- **Static-analysis cleanup** across `jllm-cli` and `jllm-harness`: method references instead of lambdas, `equals`
  instead of `==` for the CLI's `EOF` sentinel (now a plain constant), and small fixes in the context, tools,
  session and provider classes. No behaviour change intended.
- **Portable tests.** `McpStdioClientTest` no longer needs `sh`: the fake MCP server is a Java class run by the
  current JVM. `DockerSandboxExecutorTest` (since removed with the per-command docker runner) was reworked so it runs on Windows too.
- **Docs.** `docs/HARNESSES-COMPARE.md` (now `docs/comparisons/harnesses-compare.md`) added: a feature matrix of jllm against mini-swe-agent, Pi, OpenCode, Qwen
  Code and Hermes Agent (competitor columns are from memory and unverified). The root `history.md` was removed in
  favour of this file; README links updated.

## 9. Hardening review

A full code review produced about 70 findings, each decided (fix, design choice, or accepted) and then fixed in
parallel by area:

- **Security:** the file-tool jail checks real paths (symlinks, Windows junctions, `.git` aliases), checkpoints and
  backup unpacking can no longer write outside the work dir, REST tool paths are resolved before allow/deny checks,
  project settings can only add deny rules and need a trust answer before starting stdio MCP servers, web slash
  commands are scoped to the chat owner (admin-only for global ones), tool/MCP/skill toggles are per chat, and taint
  from untrusted content lasts while that content is in context.
- **Robustness:** ordered and complete event delivery, atomic writes for files, session logs and state, per-path edit
  locks, charset and line-ending preserving edits, bounded output, fetch and read sizes, a log that always pairs
  `tool_use` with `tool_result`, sub-agents reporting partial, refused or cancelled outcomes, MCP sources that reconnect
  once and are then disabled, and a startup failure on tool-name collisions.
- **Context:** fixes to compaction (summaries built from unpruned messages, the fixed part counted once, previous
  summary kept on retry, cuts inside long turns), thinking blocks stripped after rewrites, sub-agent task and recall ids
  kept under the mnemonic strategy, and a corrupt mnemonic state quarantined instead of failing every turn.
- **Layout:** the per-workdir runtime directory `.kendhar` became `.jllm`, the same name as the configuration
  directory. Existing `.kendhar` directories are not migrated.

New settings: `files.maxReadBytes`, `web.fetchMaxBytes`, `sandbox.outputLogMaxBytes`.

## 10. Web commons
`jllm-web` was split in two. `jllm-web-commons` holds the chat and file API, the harness wiring and the `jllm.*`
properties, and asks the application for `WebAuthentication`, `ChatAccess` and `HarnessIdentity`. `jllm-web` keeps the
startup, the UI and the sign-in and permissions that implement them.

## 11. Users and administration
`jllm-web` became a multi-user front end; `jllm-web-commons` was not touched.
- **Real sign-in:** login and password instead of the picker. The default password was then the hex SHA-256 of the login (now the login itself);
  stored passwords are PBKDF2 hashes. The cookie holds a random in-memory session token instead of the user id, and
  repeated failures lock the login for a while.
- **Administration page** for the `admin` role: users, roles and global skills. The `admin` role is fixed. A role's
  tool list takes `*` patterns, so a whole MCP server or REST API is granted with one entry; the editor lists every
  tool, MCP server and REST API of the harness, disabled ones too.
- **User settings:** every user changes their password, switches off tools their role allows (never more than the
  role) and switches skills on or off, for all their chats rather than per chat. Users write their own skills; admins
  write global ones.
- **Harness:** `UserPolicy` gained the user's extra skills and a filter over the settings skills; the `skill` tool
  exists whenever a user policy resolver is set. Existing chats are not migrated.

## 12. Loop guards and streaming
A second comparison, against the harnesses in the agent-harness survey (OpenHands, Gemini CLI, Claude Code, Codex,
Hermes Agent, mini-swe-agent), picked three gaps, planned in a root `extend.md` (no longer in the repository) and then implemented.
- **Stuck detection:** a per-run detector of repeated calls, repeated errors, A-B-A-B alternation and malformed
  output. The first hit adds a corrective note, the second ends the run as `STUCK` (headless) or asks (interactive),
  so a headless embedder no longer spends its whole `maxTurns` budget on a loop.
- **Verify-on-stop:** `STOP` moves inside the loop, fires for sub-agents too, and can return `continueWith` to send
  the agent back to work, bounded by `maxReentries` (then `UNVERIFIED`). A settings-level command hook (`mvn -q
  test`) runs in the sandbox and makes the common case one line of configuration.
- **Model streaming:** `ModelClient.stream` with a fallback to `complete`, Anthropic and OpenAI-compatible SSE
  parsing that assembles a response byte-identical to the non-streamed one, `text_delta` events coalesced for SSE,
  retry and provider fallback only before the first delta.

- **API:** `HarnessConfig.Loop` (stuck and verify settings), `HookResult.continueWith`, `HookContext.stop` with agent
  and attempt, new outcomes `STUCK` and `UNVERIFIED`, events `stuck`, `verify_failed`, `text_delta`, `thinking_delta`,
  `text_reset`, and `outcome` in `run_finished`. The CLI and the web UI show the new events.

`HARNESSES-COMPARE.md` gained the stuck-detection and verify-on-stop rows, and its jllm column lists the three
features. Model streaming moved out of `FUTURE.md` (since removed; see `docs/enterprise/roadmap-and-limits.md`).

## 13. Plugins, JavaScript tool and module layout
- **`run_js` tool** (module `jllm-js`): the agent runs JavaScript in a sandbox with no host access (no files, network,
  processes or `require`). Scripts reach tools only through a `tools` object. Defaults: 30 s timeout, statement cap,
  50 KB output limit.
- **Plugins from a directory:** plugins load from `pluginDir` (default `./plugins`) and are enabled per id in the
  settings. `pdf` and `docs` became plugins that can be switched on or off; each builds as a standalone jar.
- **Sandboxing and approvals:** scratch-directory jail for scripts and agents, an environment-variable whitelist, an
  approval service for tool calls, web host allow-lists with wildcards, invalid-certificate handling, and per-run or
  per-chat storage quotas. Sandbox backends: local, Docker, remote Docker, CWD and local-directory executors.
- **Tool catalog:** one catalog with per-scope tool sets; the fixed tool set keeps the prompt prefix stable. The agent
  loop was rewritten with cancellation support.
- **Web settings:** system-prompt files (append or replace), plugin enable/disable, and prices for cost estimates.
- **Module layout:** the library split into `core/` (`jllm-commons`, `jllm-harness`, `jllm-fs`, `jllm-webbrowse`,
  `jllm-apimcp`, `jllm-test-support`) and `plugins/` (`jllm-pdf`, `jllm-docs`, `jllm-js`), both under `libs/` since
  section 35. Version `1.1.0-jllm`.

## 14. OAuth for MCP servers and REST APIs
Authorization code, device code and client credentials, shared or per user. The browser flow runs through `/api/oauth`
and `/oauth/callback` (single-use state, 10 minutes, bound to the user who started it). A `TokenStore` keeps tokens in
an AES-GCM encrypted file (`JLLM_TOKEN_KEY`, rotation with `JLLM_TOKEN_KEY_OLD`) or in the OS secret store (Keychain,
DPAPI, Secret Service). A missing login gives a `login_required` tool result rather than a changed tool list, so the
cache is unaffected. Visibility lists (`allowList`/`denyList` for MCP, `allowedPaths`/`denyPaths` for REST) keep hidden
tools away from the model. Upload limits were lowered to 100 MB per file and 200 MB per request
(`JLLM_UPLOAD_MAX_FILE_SIZE`, `JLLM_UPLOAD_MAX_REQUEST_SIZE`).

## 15. Storage behind interfaces
Web users, roles, skills, login sessions and harness settings now go through interfaces, so another backend, such as
SQL, can be plugged in without touching controllers or the harness. File implementations stay the default
(`jllm.store=file`).
- **Core:** `SettingsSource` / `SettingsLayer` (global, then project, then explicit; a later layer wins) with
  `FileSettingsSource`; `FolderTrust` as an interface, with answers tied to a SHA-256 hash of the definition;
  `UserSkill` and `SkillText` for skills whose text is read on every load.
- **`jllm-web-commons`:** `UserRepository`, `RoleRepository`, `SkillRepository`, `LoginSessionRepository`, the `Role`
  record, and an optional token store supplied by `HarnessIdentity`.
- **`jllm-web`:** the file implementations (`FileUserRepository`, `FileRoleRepository`, `FileSkillRepository`,
  `InMemoryLoginSessionRepository`). `webauth/` and `tmp/` moved under `runConfigs/`.
- A MySQL store is documented in the `jllm-web` README, not shipped.

## 16. Workflows, web plugin host and OIDC
- **`jllm-workflows` plugin:** a flow engine with run, resume and wait-for-input, nested flows, clarify and classify
  steps, task approvals, ownership and unattended runs; a flow store, run store and validator; a CLI and slash
  commands. Flow tasks run through the synchronous run API (`AgentRuns.execute(RunRequest)`).
- **Plugin API in core:** `AgentRuns`, `RunRequest`, `RunResult`, `PluginEvents`, `PluginStorage`, `ServiceRegistry`, `WebContext`, `WebRequest`,
  `WebResponse`, `WorkflowApi`.
- **Web plugin host:** `WebPlugin`, `WebPluginHost`, `PluginController` (starter; `PluginApi` in web-commons) and file-backed `PluginStorage`. The
  `jllm-workflow-web` module exposed the API only; its screens were in `jllm-web` until plugins could add menu items.
- **OIDC sign-in** in `jllm-web` (`OidcClient`, `OidcController`, `OidcProperties`).
- **UI:** a flow editor (canvas, step, task and settings forms), workflow and skills panels, with parts of the admin
  and settings panels moved to shared components. Per-role permissions for flows and a sample `develop-app` flow.
- Docs: `guides/workflow.md`.

## 17. Distribution and documentation
- **Release:** `dist/release.sh` and `release.ps1` build a distribution from `dist/template` (run scripts,
  sample settings, users, roles and an example flow). Poms carry the metadata for Maven Central, and signing and
  publishing live in the `deploy` profile (`docs/sign_and_distribute.md`).
- **Docs reorganized** into `getting-started/`, `guides/`, `reference/`, `enterprise/` and `comparisons/`, with
  `why-jllm.md`, an index, a JVM landscape comparison, a coverage report and enterprise pages (security model,
  identity, governance, observability, deployment, roadmap and limits). `FUTURE.md` was removed.
- The `jllm-js` plugin's own assembly descriptor was dropped in favour of the shared build.

## 18. Evaluation module (`jllm-eval`)
A test-only module, outside the default build (`eval` Maven profile), that runs the harness features against real
models.
- **Location:** `eval/jllm-eval` (first `core/jllm-eval`), under `eval/` with the other evaluation tooling.
- **Cases:** one suite per feature of `FEATURES.md` (harness core, plugins, prompt-cache layout, context strategies),
  graded by deterministic checks (files, tool calls, server state) and an LLM judge with rubrics (`no-false-claim`,
  grounded correctness). Groups `unit`, `smoke`, `full`, `strategy`, `compaction`. Features without cases are listed
  with their reason; `FRAGILE_CASES.md` names the cases that can fail for reasons unrelated to the feature.
- **Roles:** target, judge and fast model, each with its own provider, model, endpoint and key; a connection check
  before the run; a shared `RequestPacer` keeps rpm limits with parallel test classes; a judge cache.
- **Scripts:** `run-smoke.sh` / `run-smoke.ps1` with presets in `scripts/envs/` (Anthropic, NVIDIA NIM, Ollama,
  llama.cpp with a Sonnet judge); `docker/llm.sh` / `llm.ps1` deploy a llama.cpp model on a remote GPU host.
- **Results:** per run `run.json`, per-case results and traces, `report.md` and `summary.json`; per-model baselines
  (`UPDATE_BASELINE`); a merged comparison of the latest run of every model; secrets masked in all outputs;
  `*_MODEL_NAME` names a server alias in results.
- **History:** every run adds a recap to `eval-results/history/` and a row to `INDEX.md` (pass rate, pass^k,
  tokens per trial, change against the baseline). First baselines, 148 cases: `claude-haiku-5-5` 99.3%,
  `Qwen3.6-35B` on llama.cpp 98.0% (pass^k 94.6%), both judged by `claude-sonnet-5-5`.

## 19. Fixes found by the eval
The first runs exposed model-facing wording and guard rails that were then tightened:
- **Denials:** a hook or permission-rule denial now tells the model not to reach the same result another way and to
  report the denial; a failed stop check tells it to stop and say what is missing rather than invent content.
- **Shell writes:** a `deny` rule on `write_file`/`edit_file` also denies a `bash` command writing a matching path
  (redirection, `tee`, `touch`, `cp`/`mv`, `dd of=`, `sed -i`, PowerShell file cmdlets), via `ShellWrites`.
  `web_download` is gated like `write_file`.
- **Plan mode:** a write result says the project file was not changed (the copy went to the scratch dir); a path
  refusal says the limit holds for every tool, so the model does not retry through the shell.
- **Truncated output:** offloaded tool output and `history_recall` pages say how much is not shown and to search it
  before concluding something is absent; `history_recall` `{"id", "query"}` searches inside one text.
- **Compaction:** an updated summary keeps the `Objective`, `User-Stated Facts` and `Work State` sections and restores
  dropped facts unless a bullet with the same label replaced them.
- **Model calls:** `RetryBudget` caps retry sleeps at 10 s per call and errors carry the rate-limit headers;
  `SimpleCompletion` runs helper calls with thinking off; the Anthropic client uses adaptive thinking with
  `output_config.effort`, drops reasoning blocks voided by a mask (`block_binding`) and leaves out empty system parts.
- **Tool groups:** `request_tool_group` lists every group with its tools and stays offered once all are enabled, so the
  tool list (and the cache) never shrinks.

## 20. Shell, instruction files and todos
- **Shell:** `sandbox.shell` picks the shell of the `bash` tool (default `cmd` on Windows, `zsh` on macOS, `bash`
  elsewhere; `sh` in Docker). The shell is described in the `bash` tool description (`shellDescription()`), not in the
  per-turn note, so a chat without the tool is never told about one. `LocalShell` and `ShellPaths` are shared with the
  workflows plugin.
- **Instruction files:** default `KENDAR.md`, `AGENTS.md`, `CLAUDE.md`, duplicates by content skipped.
  Directory-scoped instruction files (`ScopedInstructions`) are added to the tool results of the turn that first
  touches their directory, once per chat, keeping the cached prefix (`files.scopedInstructions`,
  `scopedInstructionsDepth`, event `instructions_loaded`).
- **Todos:** `todo_write` / `todo_read` moved to `org.kendar.llm.harness.todo` and are offered with every context
  strategy unless `context.todos: false`.

## 21. Content scanning, GPT-6.2 and workflow gates
- **Suspicious content:** `safety.ContentScanner` scans skills, instruction files, agent prompts and settings text for
  hidden Unicode, injection phrasing, download-and-run, encoded blobs, data URLs and secret exfiltration. It only
  reports: CLI lines, a web banner (`GET /api/content-warnings`) and a live `content_warning` event for scoped files;
  never stored nor sent to the model.
- **`openaiGpt62` provider:** `OpenAiResponsesModelClient` on the Responses API, which GPT-6.2 needs for tool calls.
  System parts sent as two `developer` inputs (no `instructions`) to keep them cached, stateless with encrypted
  reasoning kept as `thinking` blocks, no `temperature`, `thinking` as `reasoning.effort`.
- **Gates:** `gate.GateResultsHandler` maps one typed value (boolean, string, number, exit code) to a response of a
  closed list, never reading prose. The workflows plugin adds `BuiltinActions`: the `gate` chooser and the
  `run-command` action (exit code and output tail); steps take a `with` object of parameters, checked at save time;
  `Registry.ExplainingChooser` journals the reason of a choice. The sample `develop-app` flow reaches `done` only after
  a real test exit code 0.

## 22. Hardening 4: shared deployments
A second review of the web application, aimed at running it for several users. No backward compatibility was kept:
signatures changed and callers were fixed.
- **Network and defaults:** `web_fetch`/`web_download` got an address guard (`blockLocalHost`, `blockExtraAddresses`)
  checked on the first URL and on every redirect hop; DNS pinning is a known gap. The release template binds
  `127.0.0.1` and no longer turns admin approvals off. `jllm.web.use-real-password` replaces default passwords with
  random ones at startup (the admin one is logged once). A user on the default password is refused server-side except
  for the password change, logout and auth paths; the loopback exemption is off when `server.address` is not loopback
  or a forwarding header is present. The remote sandbox client accepts `https` (trust store, `allowInsecure`); the
  Python daemon still speaks plain HTTP and says so in a `TODO`. A Content-Security-Policy and two other security
  headers are sent on every response.
- **Auth gate:** `Gate.isOpen` fails closed and strips the context path (a `/jllm` prefix used to skip authentication);
  chat ownership uses the path variable Spring matched instead of a regex on the raw URI. `TokenKeyGuard` warns
  without `JLLM_TOKEN_KEY` and refuses to start for shared setups unless `allow-unencrypted-tokens` is set.
- **Concurrency:** `AgentService` uses `ReentrantLock`s and a bounded queue per subscriber drained on its own virtual
  thread; a subscriber that overflows is dropped with a `subscriber_dropped` event and replays from the run's events.
- **Permission core:** `ToolExecutor.decide` became a pure function, checked against the old logic over the whole
  input space. Taint now survives compaction until the next user message (`ClearedResult.TEXT` is the one shared
  marker). Path rules resolve real paths on every OS, so a symlink cannot dodge a deny rule.
- **Model clients:** the non-streamed retry, backoff and 401-refresh loop moved into `StreamingCall.send`
  (about 130 lines fewer across the three clients).
- **SQL storage:** new modules `jllm-sql` (plain JDBC, HikariCP; no JPA) and `jllm-sql-spring-starter`. The dialect
  (SQLite default, MySQL, PostgreSQL) comes from the JDBC URL alone; with the starter on the class path every store
  (users, roles, sessions, tokens, settings, chats, state, mnemonic, run logs, plugin documents incl. workflows) is
  in SQL, without it the file stores stay. Chat listing filters by principal in the query (`ChatVisibility`).
  `users.role` is a foreign key to `roles` (`ON DELETE RESTRICT`, `admin` is a seeded row); deleting a role still
  in use is a 409 naming the users, in both the file and the SQL store. The schema is one script per
  dialect (`schema.sql`) for a new database; an existing one is brought forward by versioned migration steps
  (`Schema.STEPS`) applied under the schema lock.
  MySQL and PostgreSQL drivers are downloaded with SHA-256 manifests into `.downloaded-libs/` (checkout, replacing
  `.graal/`) or `lib-ext/` (release), never bundled.
- **Tests and docs:** eval cases for the SSRF guard, taint across compaction, symlinks, admin approval and web
  injection (`FEATURES.md` section 5); real-HTTP integration tests over SQLite; an enterprise setup guide and an
  OpenHands comparison.
- **Left as `TODO` comments:** constant-time default-password check and the PBKDF2 iteration cap (`PasswordHasher`),
  TLS in the sandbox daemon. Not started: rate limits and spend caps, audit log, health and metrics, backups.

## 23. Sandbox per role
Until now the web had one sandbox for everybody, chosen at start with `jllm.sandbox`, and the default `local` ran `bash`
on the server. An administrator now chooses it per role. No backward compatibility was kept: `Role` and
`Role.admin` got a parameter, and the callers were fixed.
- **Kinds:** `none` (the default), `local`, `docker-isolated` (hardened profile, network only when granted) and
  `docker-open` (standard profile). Docker roles also pick the container scope (`chat` or `user`). `RoleSandbox` holds
  the choice; `SandboxKind` parses it, and the old plain value `docker` is rejected.
- **Router:** `RoutedSandboxExecutor` picks the runner of each call from the chat's user, then their role, with a cache
  of two seconds. `DisabledSandboxExecutor` serves `none`: the chat directories exist, but every file tool and `bash`
  throws `SandboxDisabledException`, which the model sees as the error of that call and which never offers to run
  locally. A chat without a user, an unknown role or a failing lookup resolves to `none`. Building the container runner
  does not touch docker, and the orphan sweep at start ignores a missing docker, so a role set to docker on a host
  without it affects only its own chats.
- **Web:** `jllm.sandbox` is ignored (a warning is logged); `jllm.docker-*` remain the defaults of the containers.
  `HarnessIdentity.sandboxes()` gives the sandbox of a user id. The Files tab answers 403 for a role without a sandbox.
  `run_js` does not depend on the kind: it runs in the server's engine, and only the file calls of its scripts follow
  the sandbox.
- **Storage:** `roles.settings` and `users.settings` are free-text JSON columns. The role's sandbox lives in
  `roles.settings` (`{"sandbox": {kind, scope, network}}`) or in the `sandbox` object of the role file. `users.settings`
  is a validated JSON object (`UserRepository.setSettings`), not read by anything yet. A database created before them
  gets the columns by `ALTER TABLE` at start, the one change of the schema with an upgrade path, since a missing
  column must not stop the server. A value that does not parse reads as no sandbox.
- **Admin UI:** the role editor has a Sandbox section (kind, scope, network, a plain warning for `local`). The admin
  role can be set too.
- **Web fixes found on the way:** the inline import map was blocked by the Content-Security-Policy, so the page
  failed to start; the components now import Vue by relative path. A user on the default password is now sent to
  Settings after sign-in, and the chats load only after the password change instead of failing with 403.
- **Not done:** a list of allowed container images per role with their mode (isolated or exposed); a persisted
  per-user docker host and per-role clean-up policy; tarball download; migration of workspaces on a scope change.

## 24. Harness split into domain modules
`core/jllm-harness` was split into 22 shaded modules plus 3 test-only ones, with compile-time boundaries and the
same single artifact: `jllm-harness` stays the assembly jar, the package names (`org.kendar.llm.harness.*`) and the
public API are unchanged, and `jllm-cli`, `jllm-web`, plugins and eval needed no source changes.
- **Modules:** `jllm-harness-spi`, `-auth`, `-llm` (+ `-llm-anthropic`, `-llm-openai`, `-llm-openai-responses`),
  `-sandbox` (+ `-sandbox-local`, `-sandbox-docker`), `-governance`, `-session`, `-tools`, `-context` (+
  `-context-compaction`, `-context-mnemonic`, `-context-noise`, `-context-scope`), `-agent`, `jllm-mcp` (+
  `jllm-mcp-http`, `jllm-mcp-stdio`) and `jllm-restapi`. `jllm-apimcp` was removed. Test-only modules
  (`jllm-harness-llm-test`, `jllm-harness-sandbox-test`, `jllm-mcp-test`) hold fakes and contract tests that each
  implementation module extends; they are not shaded.
- **Cycles cut first:** `ProviderNames` and `ModelClientProvider` (ServiceLoader, OpenAI-compatible tried last) replace
  the clients' mutual references; `McpTransport` does the same for MCP; `ToolResultPruner` lets the agent use the
  noise pruner without importing it; `OAuthSources.from` takes the settings lists instead of `HarnessSettings`;
  `CutPlanner`, `TokenEstimator` and `SummaryBuilder` moved to the context package; `CommandStopHook` stays with the
  assembly; skills live with the tools.
- **Commons already held the contracts:** most of the types the design planned for the spi module were already in
  `jllm-commons`, so the spi module is small. Governance and context depend on `llm`, and auth on `restapi`, which
  deviates from the first layering.
- **Packaging:** the shade plugin merges `META-INF/services` (`ServicesResourceTransformer`) and builds the sources
  jar; the Docker module depends on the local sandbox for its fallback. A layering test keeps the modules from
  importing the assembly, and the source-scanning tests read all modules.
- **Tests:** about 50 tests moved with the code they test; the cross-domain ones stay in `jllm-harness`.

## 25. Gemini, synchronous runs, flow limits and task catalogue
Branch `17-parity-with-existing-auto-harness`. No backward compatibility was kept: `OneShotModel` and
`AgentOneShotModel` were removed and the callers fixed.
- **Gemini native client:** new module `jllm-harness-llm-google` (`GoogleModelClient`, provider type `gemini`) on
  `generateContent` / `streamGenerateContent`, thought signatures kept, key only in the `x-goog-api-key` header. Optional
  `grounding` (Google Search, source URLs kept as untrusted data) and a `Google` tool group. The OpenAI-compatible
  Gemini provider was dropped.
- **Synchronous run API:** `AgentRuns.execute(RunRequest)` returns a `RunResult` (`RunStatus`, `ToolLimit`, approvals
  `DENY` or `COLLECT`, mandatory timeout, optional turn budget). Implemented by `RunExecutor`, with `RunBudget` and
  `RunTrace` in `jllm-harness-agent`. `SubAgentRunner` and `SubAgentTool` got a per-agent and per-batch timeout.
- **Turn extension:** the opt-in tool `request_more_turns` (`loop.turnExtension.*`), capped per run.
- **Limits:** global `RunLimits` and per-user `UserLimits` (administrator only), in `jllm-web` (Admin, Limits tab,
  `GET/PUT /api/admin/config/limits`, `PUT /api/admin/users/{id}/limits`), file and SQL stores (new schema columns).
- **Flow tool limits:** `FlowToolSwitches` and `FlowToolSwitchService`: an administrator limits the tools of a flow or
  task (`allowedTools`); the limit holds for sub-agents and `run_js` calls; users can switch flow tools off for
  themselves (`UserFlowToolSwitches`).
- **Workflows:** answers as a JSON Schema (`AnswerSchema`, own validator, no `$ref` outside the schema, bounded
  checks); a task catalogue (`TaskDef`, `TaskStore`, versioned, `vars`, run on its own, roles); a wall-clock limit on
  every task (`timeoutSeconds`, `taskTimeoutSeconds`); tasks run through `AgentRuns`; flow editor additions
  (`AnswerEditor`, `FlowToolsForm`, `TasksPanel`).
- **Spring:** new `jllm-harness-spring-starter` (`jllm.harness.*`: `AgentHarness` and model client as beans, no web
  layer).
- **Docs:** workflow guide, usage, Spring Boot and embed-in-Java guides, README module table.

## 26. Hardening 6: Docker TLS and shared sandboxes
An external readiness review of the Docker branch (no CI, TLS documented in one place and denied in another, no
evidence for the TLS boundary) and the open limits of issue 31 became a hardening plan.

- **Refused by default:** a plain `tcp://` `DOCKER_HOST` (the pinned certificate is read through that channel) and a
  remote daemon on all interfaces with an empty `allowedClients`; `allowInsecure=true` or `0.0.0.0/0` opt out on
  purpose.
- **Certificates:** lifetime `max(retentionDays, 90)` days (cap 398, was 30). Generated certificates rotate in place
  through the daemon's `POST /rotate-cert` (new connections only, background processes survive), also while busy and
  from the idle sweep; recreation is the fallback. Operator certificates are reloaded from disk and warned about 14
  days before expiry; the daemon reports `certNotAfter` in `/health`.
- **Daemon limits:** connection cap, idle timeout, 16 MiB request bodies (256 MiB only for file upload and workspace
  restore).
- **Shared registry:** `SandboxLeaseStore` (SQL table `sandbox_leases`, in memory by default): any web node serves any
  container, the idle sweep respects the lease and the shared last-use time, a create race ends in an attach, and
  contention retries for up to 10 seconds. A run in flight still lives on its node.
- **Config and isolation:** `HarnessConfig.Docker` got a builder as its only construction point;
  `sandbox.docker.runtime` selects gVisor or Kata.
- **Decided:** mutual TLS deferred (token, pinned certificate and `allowedClients` as IP filtering are enough while the
  daemon is on a private network).
- **Release assurance:** CI workflows for build, tests, the OWASP scan, the Docker tests, an SBOM with provenance, an
  image scan and a license report; threat model, acceptance criteria and incident response in
  `docs/enterprise/threat-model-and-acceptance.md`; the stale TLS limits fixed.
- **Not verified:** full build and coverage, the MySQL and PostgreSQL lease queries, the workflows on GitHub, a real
  remote Docker host, gVisor and Kata. Open: audit store, quotas, least-privilege Docker credentials, Kubernetes, a
  penetration test.

## 27. LiteLLM, spend control, audit and enterprise readiness
Branch `15-litellm-integration` (two commits, `eb0b7e8a` and `9b8b7d94`). No backward compatibility was kept.
- **LiteLLM provider:** new module `jllm-harness-llm-litellm` (provider type `litellm`), an OpenAI-compatible client that
  sends attribution fields and reads the cost the proxy reports. JLLM provisions one virtual key per user
  (`LiteLlmAdminClient`, `LiteLlmKeyProvisioner`) with the limits of the user's role (`LiteLlmLimits`: budget, requests
  and tokens per minute, allowed models); the proxy enforces them. The master key is only an `${ENV_VAR}` reference.
  Guide: `guides/litellm.md`.
- **Pricing and budgets:** `ModelPricing` and `PricingModelClient` price calls; `CostBudget`, `BudgetGuard`,
  `RoleBudgetGuard` and `UserBudgets` stop a user at the limit; spend is kept per user (`SpendingManager`, file and
  SQL). The web has a Spend panel and `SpendApi`.
- **Per-role rate limits:** `RoleLimits` and `LimitsPlugin` (web-commons) apply the limits of the user's role;
  `AnonymousLimitInterceptor` (web-spring-starter) limits unauthenticated requests; `RateLimiter` is wired in
  `WebAuthConfiguration` (`RateLimitHttpTest` covers it over real HTTP). Guide: `../enterprise/role-limits.md`.
- **Audit log:** `AuditStore`, `AuditRecord` and a hash-chained `AuditChain` with `AuditVerification`; file store
  (`jllm-audit` plugin) and `SqlAuditStore`; `AuditApi` for administrators.
- **Backup and restore:** new module `jllm-web-backup`: one zip with a manifest and SHA-256 per entry, sections for
  configuration and data, encrypted secrets, a scheduler, restore, and a maintenance mode; admin-only, with a Backup
  panel (`enterprise/backup-and-restore.md`).
- **Health:** `HealthApi` and `HealthChecks` with a `HealthController` in the Spring starter. An alerting recipe lists
  the log and endpoint signals and marks the gaps (`enterprise/alerting.md`).
- **Fake provider:** `jllm-harness-llm-fake` (provider `fake`, model `echo`): offline and deterministic, scripted
  replies, tool calls and latency. Used for permission-matrix, robustness and safety tests and for the `deploy/demo`
  Docker demo (with a fake OpenAI server). The chat id is now passed through to the calls that need it.
- **Errors:** a `HarnessException` / `HarnessFailure` hierarchy replaces ad-hoc exceptions
  (`LoginRequiredException`, `TokenCipher` and others); `CONTRIBUTING.md` states the rule.
- **Deployment:** `deploy/compose` (compose file, Caddy reverse proxy, LiteLLM config, Postgres init), release and
  setup scripts under `scripts/`, and a settings hierarchy reference (`reference/settings-hierarchy.md`).
- **Docs:** enterprise pages for authn/authz, a pilot admin guide and template, least-privilege Docker API, open test
  recipes, and legal templates (terms, privacy, cookies, acceptable use).
- **Rate-limit counters behind an interface:** the token buckets of `RateLimits` sit behind the `RateLimiter` interface;
  `InMemoryRateLimiter` (per node, cleared by a restart) is the only implementation and is passed to `RateLimits` at
  construction. A shared Redis implementation is an open evolution on the TODO (together with the other per-node abuse
  state and the kill-switch propagation).
- **User lifecycle and retention:** `UserLifecycle` and `UserDataSteps` delete a user and export their data;
  `RetentionSweep` applies retention and removes users whose account has expired (`expires_at`, schema step 10).
- **Abuse control and run switch:** `AbuseControlApi` and `DisabledUsers` disable users; `RunsSwitch` and
  `RunStartGate` stop new runs from starting.
- **Usage, legal, feedback, demo:** `UsageApi` (usage page, CSV); `LegalApi` serves the legal pages (terms, privacy,
  cookies, acceptable use); `FeedbackApi` (in-app feedback, per user, part of the user's export); `DemoContent`
  (demo skills, a flow and a getting-started chat).
- **CLI:** `StoredProviders` (web-commons) with `ProvidersCommand` and `PriceCommand` in `jllm-cli`.
- **Observability plugins:** `jllm-otel` (OpenTelemetry spans), `jllm-micrometer` (timers and counters) and
  `jllm-trace` (per-run JSONL trace), with the Spring starters `jllm-otel-spring-starter` and
  `jllm-micrometer-spring-starter`; `jllm-audit-siem` forwards the audit trail to a SIEM.
- **Supply chain and tests:** `docker/web/Dockerfile` for the web image; Trivy scans of the sandbox and web images in
  `.github/workflows/supply-chain.yml`; `test/stack` (`zap_baseline.py`, `load_test.py`, `litellm_smoke.py`,
  `stack.py`); issue template `.github/ISSUE_TEMPLATE/pilot-feedback.yml`.
- **Atomic budget admission:** `SpendingManager` replaces `UserSpendRepository` (`FileSpendingManager`, `SqlSpendingManager`): a turn is
  begun before the model call (admitted while the spend, turns in flight included, is below the limit; one turn more is
  allowed), then settled with its cost or released; `BudgetGuard` is `begin`/`settle`/`release`/`add`.
- **Backup completed:** opt-in whole-archive encryption (AES-256-GCM in 64 KiB chunks, `ArchiveCrypto`; an encrypted
  archive always needs the passphrase to restore or validate); the `chat-state` section (sub-agent run logs and state
  documents); after a restore, the per-user LiteLLM keys are synced best effort; the jar's `backup`, `restore` and
  `maintenance` subcommands (`BackupCli`, passphrase only from an environment variable or stdin); round-trip tests on real
  PostgreSQL and MySQL in Testcontainers. The CLI gets `/settings export|import` for its settings file.
- **Failures shown to the model and the user:** every module that ships jllm classes is checked by a
  `HarnessFailureHierarchyTest`; boundaries (run loop, tool dispatch, workflow steps, REST, health) show a failure's
  message only when it is a `HarnessFailure`, any other throwable is logged and shown as its type. Tools refuse on
  purpose with `ToolInputException` and `ToolRefusedException`; a failing health check throws `CheckFailed`.
- **Plans:** the `backup-restore`, `litellm` and `saml` plans are finished and removed, and the plans now list only open
  work (backup and pilot leftovers, hardening 6 leftovers, the enterprise and secdoc tracks, the eval runners).

## 28. SWE-bench runner made safe (`eval/jllm-swe`)
Review of the first runner (it had not been run yet) found that a real model would have worked on the host: the clone
carried the fix commit, the user's `~/.jllm` leaked in, and the agent had no repo environment. Changed, without
backward compatibility:
- **Container backend:** the agent runs in the official SWE-bench instance container (Docker SDK, `put_archive` /
  `get_archive`, no bind mounts, memory 4 GB, 2 CPUs, JVM `-Xmx1g`) with a pinned Temurin 21 JRE and the jar copied in
  under `/jllm`. Exec output and exit status are read through files, so a daemon behind `wslrelay` cannot lose them.
  Real runs need an `--internal` Docker network (the model endpoint attached); fake runs use `network_mode=none`.
  Removing the container is the hard-timeout kill. The host path stays for fake runs on a local fixture only.
- **History:** the instance image already ends with a `SWE-bench` setup commit on top of `base_commit`; the runner
  strips remotes and refs, expires the reflog, prunes, and fails the instance as `setup_failed` unless
  `git rev-list --all` equals `git rev-list HEAD`. The patch is taken against that commit, also after a crash or a
  timeout.
- **Fixed profile:** `eval/jllm-swe/settings.json` (no fast provider, web tools, sub-agents, MCP and REST denied, file
  tools limited to `/testbed` and `/tmp`) with an empty `jllm.home`; the hashes of settings, jar, JRE and system prompt
  are recorded. Any denied call is a `setup_error`.
- **Fake modes:** `gold` (replays the gold patch, scored and expected 100%), `noop`, `edits` (offline fixture).
- **Runs:** `--trials`, `--workers`, `--resume`, questions and a confirmation before a run (default 3 instances, 1
  trial), an estimate, no cost caps by default (opt-in caps mark a run "capped"), a clean stop with exit code 75 on a
  provider usage limit. Scoring reads the harness report into `resolved` / `unresolved` / `error`; fake runs stay out
  of the benchmark index. Default dataset: SWE-bench Lite.

## 29. First full SWE-bench run and the eval index
The runner was run on the whole of SWE-bench Verified mini (50 tasks) against Claude Haiku 5.5, next to the
mini-swe-agent reference on the same instances, limits and scorer. Both resolved 36/50 (72%); jllm used 116k tokens per
task (5.8M, $0.24 for the 50) against 187k for mini-swe-agent (9.4M, cost not recorded), mostly cache reads. With 50
tasks one task is 2 points (about ±12 points at 95%), so the result is a tie on score and a difference only in tokens.
- **Batches:** `run-jllm` runs the instances in batches of 5 (`--batch-size`, `0` = one run). Each batch is its own
  run, scored and pruned before the next, so the Docker disk holds one batch of instance images. A failed batch is
  retried once, then listed with its resume command; a total (`<stamp>-total.md`) is written at the end.
  `run-jllm` and `run-mini` replace `run`, and `run-mini.sh|.ps1` runs the reference with the same options.
- **Defaults:** dataset SWE-bench Verified mini (was Lite); `--workers` 2 and `--score-workers` at most 2, because 3
  workers made a remote daemon (6 CPUs, 16 GB) stop answering.
- **Disk and network:** `--prune-images` removes the instance images no longer needed (after scoring when scored);
  `--net closed|open` chooses the internal network or the internet, and an open run is recorded `"isolated": false`.
- **Resume:** `setup_failed` runs end incomplete (exit code 3) with the resume command; the environment variables are
  not stored in `run.json` and must be set again.
- **Prompt:** the system prompt tells the agent to run the existing tests covering the code it changed before
  finishing, to fix failures its change causes, and to change the code (or the test, if the test is wrong) instead of
  forcing a pass.
- **Eval index:** `eval/index.md` holds one row per full run of every harness (date, harness, model, status, passed,
  cost, tokens per task, commit), built by `mainindex.py` from the run reports; the root README quotes the result.

## 30. Several web nodes (`jllm.cluster=redis`)
`jllm-web` went from one node to several nodes on one SQL store, with no sticky sessions. SQL keeps the durable data;
Redis holds only coordination (expiring keys, counters, locks, leases, streams, signals) and may be lost. No backward
compatibility was kept.
- **Ports:** new module `core/jllm-cluster` with five ports (`ExpiringStore`, `SharedCounters`, `LeaseLock`,
  `ClusterEvents`, `ClusterSignals`), the `Cluster` facade (`runAsLeader`, `failOpen`, `alive`) and an in-memory
  implementation, the single-node default. `plugins/jllm-cluster-redis` (Lettuce) and its Spring starter implement them
  on Redis; the release ships both in `lib-ext/cluster`. `jllm.cluster=memory|redis`; `redis` needs `jllm.store=sql`, else
  startup fails. One contract suite (`ClusterContractTest`) runs on both.
- **Outage behaviour per port:** lockouts and approvals fail closed, rate limits fail open (counted), sweeps skip the
  cycle, the event feed degrades to the owner node's buffer, handshakes fail with a clear error, readiness fails
  (`RedisOutageTest`).
- **Shared basics:** OIDC and OAuth handshakes on `ExpiringStore` (a callback may land on any node); `LoginThrottle`
  and the rate limits on shared counters (`SharedLoginThrottle`, `SharedRateLimiter`, `SharedUsageLedger`, so the
  admin usage view is cluster-wide); settings changes reach every node through `ClusterSettings` (runs switch, disabled
  users, maintenance, providers); one node runs the expiry sweep, scheduled backups, retention and snapshot retention
  (`runAsLeader`); LiteLLM key sync and restores under leases.
- **Containers from any node:** `sandbox_leases` stays in SQL as the record, with times from the database clock; a stable
  node id (host name) and a node liveness lease (`NodeLiveness`); the lease is taken before create, start and stop, so a
  rolling upgrade does not recreate a live container; a dead holder's container is taken over on use or stopped by the
  host sweep leader; the orphan sweep covers every allowlist host, one leader per host; opt-in `least-loaded`
  placement; user drop and disable reach every node. `TwoNodeDockerAcceptanceTest` runs two harnesses on one real
  Docker host.
- **Workspace snapshot store:** new module `core/jllm-snapshot` (`WorkspaceSnapshotStore`, encrypted with an
  operator key, retention) with local, S3-compatible (SigV4, no SDK, tested on MinIO) and restic implementations;
  selected in the admin UI (Snapshots). It replaces every backup tarball and `BigFilesStorage`. A snapshot is taken
  after each file-changing step and at run end, never while a command runs, and linked to the chat step in SQL
  (schema 15, `workspace_snapshots`).
- **Runs from any node:** a run executes on the node that holds its lease (`run:<chat>`); events go to Redis Streams,
  so any node serves the live feed and a reconnecting client catches up from its last event id; approvals, cancel and
  steer (sub-agents too) are routed to the owner node; taint and chat grants are re-read at run start; plugin SSE goes
  through signals.
- **Failover:** a run whose node died (run lease expired, node not alive) is taken by another node, which restores the
  snapshot of the last finished step and continues from the stored log. Calls without a result are answered as
  interrupted, by `ToolKind`, and the model decides; nothing is run again. What run-scoped state is lost or rebuilt is
  stated per class. Audit `run.failover`, client event `run_failover`.
- **Lifecycle:** deleting a user also removes their snapshots, step links, lease rows and Redis keys, and waits for
  their runs on every node; a Docker host can be marked lost, and its users are restored from their newest snapshots on
  other hosts.
- **Metrics:** `HarnessMetrics` gained `activeRuns`, `sandboxContainers` per Docker host (`SandboxEvent.containersPerHost`;
  a host whose containers are gone reports 0), `snapshot` (size, bytes added, time; fed from the step links by
  `HarnessFactory.measured`) and `snapshotLag` (`RunGuards`: from the first unsaved change to each snapshot attempt,
  outcome `taken`, `busy` or `failed`). Micrometer: `jllm.runs.active`, `jllm.sandbox.containers{host}`,
  `jllm.snapshot.size|added|duration{reason}`, `jllm.snapshot.lag{outcome}`, and in `MicrometerPlugin`
  `jllm.cluster.errors` (`Cluster.errorCount`, counted by `RedisBackend` and the stream and signal readers) and
  `jllm.cluster.fail.open`. Every node exports its own values.
- **Two-node test:** `test/compose/compose.cluster.yaml` (Redis, PostgreSQL, MinIO on loopback; test only) and
  `test/stack/cluster_nodes.py` run two node processes of the jar on the `fake` provider and kill nodes on purpose:
  shared sessions, provider, snapshot store and kill switch; lockout across nodes; a run watched from the other node;
  kill mid-run (takeover, catch-up from the last event id, restart under the same id); kill while holding a container
  (the other node reaches it); Redis stopped and back; sweep leader change; a deleted user leaves no container. 40 of 40
  checks passed on 2026-12-12 (Windows, Docker Desktop).
- **Docs:** the single-node limit is gone from the enterprise pages, the sandbox guide, the settings hierarchy and the
  cluster starter README; what stays per node is listed (exec tunnel of a container without network,
  `serializeRuns`, `maxParallel`, last-seen time, the `shared-local` sandbox); Redis high availability is the operator's
  choice. Stale statements fixed: the orphan sweep covers the allowlist hosts too.

## 31. `run_js` in the container and plans as issues
- **`run_js` in the chat's container:** new plugin `plugins/jllm-dockerjs` runs scripts through a native-image
  GraalJS runner inside the sandbox container (`docker/sandbox/jsrunner`). A launcher (`jsrun`) sets rlimits, a private
  run directory and a minimal environment, relays a line protocol (`PROTOCOL.md`) and kills the whole process group;
  `jskill` stops a run. Tool calls from the script go back to the server. The image is checked against a pinned digest,
  with seccomp and AppArmor profiles. In user scope the script container is shared by the user's chats. Docker ITs run
  nightly and manually only. A spike on Linux amd64 found that the native image needs about 32 GiB of address space, so
  the launcher margin became 36 GiB.
- **macOS launcher fix:** `RLIMIT_NPROC` is applied only on Linux; macOS counts it for the whole user and the runner
  could not fork.
- **Cluster test race:** the cross-node cancel test released the blocked tool at once, so the run could end before the
  cancel arrived through Redis. The tool now waits for the cancel.
- **Test support split:** Docker test helpers moved to `core/jllm-test-docker`.
- **Plans:** the old plan files were turned into issue drafts under `plans/` (goal: delete the plans and track
  everything as issues). Version `3.0.0-jllm`.

## 32. Guided setup, the eval runner and harness-bench
- **Guided setup (`jllm-setup`):** a separate program, shipped only in the release zip (`jllm-setup.jar`, `run-setup.sh|.cmd`;
  `setup.sh|.ps1` offer to start it) and never published to Maven Central. It serves a local page on `127.0.0.1` with a
  random per-start token and writes the jllm configuration in groups: start source (last draft, a `.jllm` directory, a
  SQL store or empty), models with a connection test, plugins, REST APIs and MCP servers with a reachability test, the
  Docker image catalog, roles (tool patterns checked against a tool catalog built from the providers, plugins and API
  operations, sandbox kind, budgets and limits), users, a review against the current configuration, and the run
  command. Every change goes to a draft first; nothing outside it is written before the review is confirmed. Security
  levels quick start, standard and hardened set the defaults; the review asks to confirm every weaker setting.
  Installation choices are kept in `setup.json` next to the jar. Supporting changes: the file user and role
  repositories moved to `jllm-web-commons`, `RestApiToolProvider.operations` lists API operations without building the
  tools, `PermissionRules.argumentField` is public.
- **Eval runner (`eval/jllm-eval-runner`):** a local web app that replaces the shell scripts and the Python packages
  of `eval/` (`eval/common`, the harness-bench and SWE-bench runners). Pages: checks, environment, jllm-eval, llama.cpp
  server, harness-bench, SWE-bench (jllm, mini-SWE-agent, opencode), reports, jobs, runs, results. Each bench page is a
  form with the exact commands, a cost estimate from earlier runs of the same model, batches, resume and a confirmation.
  The eval report code moved from test sources to `eval/jllm-eval-report`; presets moved to `eval/jllm-eval/presets`.
- **Eval store (`eval/data`):** one `<eval>.jsonl` per eval (one line per run) and half-year
  `<yyyy><A|B>.<eval>.detail.jsonl` files (one line per task result), merged with `merge=union`. `eval/index.md` and
  the per-eval pages are generated from them; a run has a detail flag, a Markdown note, rebuild and delete. The old
  `eval-results/history` files and `eval/results.json` were imported and removed.
- **harness-bench:** runner for Qihoo360/harness-bench (Software Engineering domain, 71 runnable tasks) with jllm,
  opencode and mini as agents, plus `reference` (graded seed with the reference tests, expected 100%) and `fake` modes;
  trials, batches, resume, a task-by-task comparison of runs. A model proxy inside each agent container enforces the
  turn limit, sets temperature and thinking, clamps output tokens and counts calls and tokens, so every agent runs
  with the same settings. First runs on the 71 tasks: Claude Haiku 5.5 jllm 29, opencode 28, mini 26; Qwen4-35B-A3B
  jllm 27 and opencode 27, with jllm at about half of opencode's tokens per task.
- **SWE-bench:** opencode added as a third agent next to jllm and mini-SWE-agent, on the same instances and scorer.
- **Thinking tokens:** `Usage` carries `reasoningTokens` and `estimatedReasoningTokens`; when the provider reports no
  count it is estimated from the reasoning text (one token per four characters, at most the output) and priced as
  output. Chats store both (SQL schema 16); the CLI JSON report gains `thinking` and `thinkingSource`.
- **Providers:** `cacheControl` (type `litellm` only, rejected elsewhere) adds Anthropic `cache_control` breakpoints on
  the system and trailing message for a LiteLLM entry routed to Claude. Qwen and Gemma models get
  `chat_template_kwargs.enable_thinking` without a `reasoning_effort`, which their template rejects in combination.
  CLI options `--thinking` and `--temperature` override the provider for the session.
- **Approvals:** grants chosen in an approval (tool, command, directory, host) are stored while the chat's dialog lock
  is held, so calls queued behind it do not ask again; the CLI echoes the typed answer.
- **Fixes:** the remote file backend retries read-only calls when the daemon drops the connection right after a
  container restart (writes are never retried); `JAVA_HOME` joins the default environment whitelist.

## 33. Node id safety
- **Liveness:** a process is live once it took its liveness lease (`NodeLiveness`) and until another process holds
  it. A process started while Redis is down, or whose node id another process holds, starts no run, uses no sandbox
  container, runs no leader job and fails readiness; one whose id another process holds stays that way. Run leases
  are owned by the process (`<node>#<process>`), so two processes with one node id never share a run; sandbox leases
  stay owned by the node id, so a restarted node finds its containers.

## 34. Failure paths fail closed
An external review of the sandbox, backup and tool code found that several failure paths were weaker than the normal
path. Checked against the code, these were changed:
- **Tool argument validator:** a validator that throws now refuses the call (invalid-arguments result, WARN logged).
  Before, the call ran unvalidated.
- **`ProjectGuard` (CLI host project):** a protected path that cannot be read is no longer treated as missing. An
  incomplete snapshot before a command refuses the command; a path that cannot be checked, removed or restored
  afterwards makes the result exit code 126 with a `SECURITY:` message. Before, a directory made unlistable by the
  command could hide a new git hook.
- **Local shell:** background children are killed when the command ends, not only on timeout or cancel. On Linux the
  command runs under `setsid` and its session is found through `/proc`; on Windows and macOS the process tree is
  collected while the command runs. An environment marker was tried first and dropped: it broke the environment
  whitelist.
- **Backup records:** a record that exists but cannot be read raises `CorruptRecordException` instead of reading as "no
  backup"; the file store writes with an atomic move and always removes its temporary file.
- **Backup generations:** each backup commits its own image tag (`jllm-backup/<kind>-<owner>:g<generation>`) and the
  record is written last, so a failed record write leaves the previous backup intact. Older images are pruned by the new
  clean-up setting `keepImages` (default 0; global settings, setup wizard, per role); expiry and user drop remove every
  generation.
- **Archive restore:** `WorkspaceArchive.unpack` extracts into a staging directory and checks every destination path
  before moving files in place, so a bad or truncated archive leaves the destination unchanged. `.GIT`, `.git.` and
  `:stream` spellings of the protected directories are skipped too.
- **Memory:** workspace backups and per-step snapshots stream through temporary files (`DaemonClient.download`,
  `BoundedBody.ofFile`) instead of holding the archive in memory.

Two points of the review did not hold against the code: web fetch already blocks local addresses by default
(`web.blockLocalHost`), and the backup snapshot already had a unique id before the record was written.

## 35. Docker Compose bundle and the `libs/` folder
- **Docker Compose bundle:** the guided setup writes, for the web, a zip that starts the configured jllm-web with
  `docker compose up -d --build` (`DockerBundle`): the image with the jar, `lib-ext` (GraalJS without the macOS and
  Windows isolates) and plugins; the database filled from the draft (PostgreSQL or MySQL through an init image, SQLite
  as a seed copied to the data volume); a Caddy TLS proxy; a `.env` with a generated token key and passwords. Files are
  built into images, never bind-mounted, so a remote Docker host works. The zip goes to the draft folder and the file
  manager opens on it. The host Docker socket is mounted only on request, with the Docker CLI in the image.
- **Several nodes:** 2 to 8 nodes add Redis and MinIO; the snapshot store pointing at MinIO is seeded into the
  database, so every node shares it from the first start. Checked on a two-node stack: sessions on both nodes, a
  stopped node skipped by the proxy.
- **Found by running the bundles:** the token key must be standard base64, SQLite JDBC and GraalJS load native
  libraries from `/tmp` (the tmpfs needs `exec`), GraalJS needs a writable resource cache, and in a container the
  `shared-local` sandbox cannot run commands (no bwrap).
- **Layout:** `core/`, `plugins/`, `web/`, `frameworks/` and `jacoco/` moved under `libs/`; the front ends, wizards,
  eval, docker, deploy, samples and scripts stay at the root.

## 36. Failure and disaster recovery drills
- **Multi-node test:** `test/stack/cluster_nodes.py` runs three nodes. PostgreSQL and MinIO sit behind a TCP gate of the
  script, and one node reaches Redis through its own, so an outage is a cut that keeps the services' data. New checks:
  PostgreSQL cut and back, the snapshot store cut (a sandbox run still finishes, snapshots resume), and a node cut from
  Redis with a run in flight (another node takes it over; the cut-off node is ready again once it reaches Redis).
  `--report FILE` writes the evidence as JSON (commit, jar SHA-256, checks with times, measured times).
- **Disaster recovery drill:** `test/stack/dr_drill.py` loses a whole two-node site and rebuilds it twice, from a
  PostgreSQL dump and from the jllm archive, and measures each recovery time; runbook in
  [Disaster recovery](../enterprise/disaster-recovery.md). `.github/workflows/cluster-drills.yml` runs both on release tags.
- **Found by the drills:** the dry run compared a sandbox workspace snapshot by its zip size against the snapshot's
  workspace size, so it always said `replaced`; it now compares the bytes of the files. During a partial partition the
  cut-off node can save the chat first, and then the taking-over run is the one refused: the docs said the opposite.
  The stream watcher of the test replayed earlier runs and matched their results; it now reads only its own run, and
  answers the tool confirmation the injection guard asks for once a chat holds tool output.

## 37. Plugins that describe themselves, with screens
- **Descriptor:** every plugin implements `JllmPlugin`: an id and `describe()`, a `PluginDescriptor` with a description,
  settings, user connections and menu, readable without installing the plugin. A `SettingField` has a type, a range or
  options, and the levels it can be set at: global, role or user, the most specific one wins. The host draws the forms
  (Admin > Plugins, the role editor, Settings, and the setup wizard for the global level), checks the values and stores
  them. Values apply from the next call, except the fields marked as needing a restart.
- **User connections:** a plugin declares an account on another system (`UserConnection`, a login or a pasted token);
  the host does the login, keeps the token and gives the plugin the headers of a call.
- **Screens:** the first version showed a page of the plugin in a sandboxed frame, with a bridge for its API calls. It
  was dropped before any plugin used it: the policy of the frame blocks the compilation of Vue templates at runtime and
  the browser's dialogs, and every page would have needed its own Vue and styles, while the jar of the plugin already
  runs with the rights of the server. Now a plugin adds menu items (`PluginMenu`, `MenuItem`), whose Vue component loads
  directly in the main view and imports what `host.js` offers. The accepted cost: a screen runs with the session of the
  signed-in user, so installing a plugin means trusting it.
- **Workflow screens:** Flows, Tasks and Runs moved from `jllm-web` into `jllm-workflow-web`, as menu items. This
  replaces the rule that the module exposes APIs only.
- **UI tests without a browser:** the shipped scripts run in GraalJS on a simulated DOM (linkedom), in JUnit, with
  canned answers or a real server. The driver is a test-only module, `libs/web/jllm-test-ui`, shared by `jllm-web` and
  the plugins. It has no CSS, layout or browser policy, and the pages of the wizard are not covered. The check that
  every template compiles found two that did not: the step form of Flows and the Tasks screen.
- **Fixes:** under a context path the UI called the API at the root of the server, the identity provider sign-in
  returned there, and API responses lacked `Cache-Control: no-store`. A very long plugin file path overflowed the stack.
  A Runs screen closed while it loaded left its listener behind. The question of a step showed its `{{...}}` slots
  instead of the values, in the title, in the recorded decision and in the prompt of a model that decides. The `pattern`
  of eight name fields, the login of a new user among them, did not compile in browsers, which read it with the `v`
  flag, where a `-` in a class needs a backslash, and was silently ignored; a test now compiles every pattern that way.

## Overall direction
- **Where it lives:** an embedded component, then a standalone library with a CLI, then a web front end, then a
  plugin host with workflows and pluggable storage, then a harness split into domain modules behind one jar, then a synchronous run API with per-user limits that workflows and embedders share, then several web nodes on one
  SQL store and Redis, with failover of runs and containers, then plugins that declare their settings and add their own
  screens.
- **Model target:** Anthropic, then local llama.cpp/Qwen, then small models, then OpenAI's Responses API (GPT-6.2).
- **Context management:** three-tier compaction, then opencode-style compaction, then a second strategy that never
  rewrites the log, then a budgeted one with offloading and a task list.
- **Permissions:** one approval flag, then a mode-by-tool-kind matrix, then sub-agents inheriting the parent's
  permissions, then per-user roles narrowed by each user's own settings, then a sandbox kind per role.
- **Hardening:** a full review pass closing jail escapes, races and unbounded reads before adding features, then a
  second one for shared deployments (address guard, fail-closed gate, token key, SQL storage), then one for remote Docker (TLS refused-by-default, certificate rotation, shared sandbox leases), then an enterprise pass (audit log, spend budgets, retention, abuse control, supply chain).
- **Operations:** none, then a LiteLLM proxy with per-user keys, spend budgets, a hash-chained audit log, backup and
  restore, and health endpoints, then per-node metrics for runs, containers per host, snapshots, failovers and the
  cluster backend.
- **Verification:** scripted fake models, then a live eval suite against real models with a recorded history and
  baselines, whose failures drive the wording of what the model is told, then a SWE-bench run in containers scored
  by the official harness and compared with mini-swe-agent, then a two-node test that kills nodes on purpose, then
  one eval runner with a tracked result store and harness-bench runs against opencode and mini under the same limits,
  then outage and disaster recovery drills, then tests of the web UI on a simulated DOM.
- **Unchanged throughout:** the prompt-cache prefix must stay byte-stable.
