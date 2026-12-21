# Usage

Harness reference: build, permission modes, settings file, embedding and the event contract. Front-end specifics are in
[jllm-cli](../../jllm-cli/README.md) and [jllm-web](../../jllm-web/README.md).

See also: [TOOLS](../guides/tools.md), [MCP and REST APIs](../guides/mcp.md), [SKILLS](../guides/skills.md), [EXTENDING](../guides/extending.md),
[CACHES](caches.md), [INTERNALS](internals.md).

## 1. Build

The modules are part of the `jllm` Maven reactor. Java 21.

```sh
mvn -pl jllm-harness -am package            # jar, sources jar, test-jar (HarnessTestSupport)
mvn -pl jllm-harness -am package -Prelease  # also the javadoc jar
```

This jar is the library only. The front ends are separate modules:

| Module | What | Doc |
|---|---|---|
| `jllm-cli` | terminal chat, shaded runnable jar | [jllm-cli/README.md](../../jllm-cli/README.md) |
| `jllm-web` | Spring Boot REST + SSE API and Vue chat UI | [jllm-web/README.md](../../jllm-web/README.md) |

## 2. Command line and web front ends

Flags, startup directories, the interactive session and the approval prompt are in the
[CLI README](../../jllm-cli/README.md); `jllm.*` properties and the REST/SSE API are in the
[web README](../../jllm-web/README.md). Both build the same `AgentHarness`, with `CwdLayout` (built through `SandboxFactory`) and the
`FileChatSessionStore` and `FileHistory*` stores, and have **no isolation**: shell commands run as the current user.

## 3. Slash commands

Handled by `SlashCommands` without calling the model (except `/compact`). Shared by every front end; the CLI and the
web `POST /api/chat/{id}/messages` endpoint both route through it. The full table is in the
[CLI README](../../jllm-cli/README.md#slash-commands). Menu toggles (`/tools`, `/mcp`, `/apis`, `/skills`) live in memory
only; the settings file is the startup default.

### Saved chats and restarting

Chats are saved under `<history root>/<chatId>/` (`session.json` row, `<agentId>/messages.jsonl` log, plus the context
state files) and survive a restart. Nothing is restored silently:

- **CLI**, at startup. No saved chat: a new chat. One saved chat: `Continue it? [Y/n]`. Several: the newest is offered
  with `[Y/n/l]` (`l` = numbered list, `n` = new chat). The last 6 messages are printed on resume.
- `--resume prompt|no|<id>`: `prompt` (default) asks as above; `no` always starts a new chat; `<id>` (unique prefix
  accepted) opens that chat, an unknown id fails. `--prompt` runs and piped stdin never ask.
- `/chats` lists id, title, message count and last update (current marked); `/resume <id|prefix>` switches;
  `/chats delete <id|prefix>` deletes one (not the current); `/chats clean [days]` (default 30) lists the chats not
  updated for that long and deletes them after `/chats clean confirm`.
- **Web**: `GET /api/chat` lists the saved chats (`chatId`, `title`, `messageCount`, `updatedAt`), `GET /api/chat/{id}`
  loads one. The UI shows the chat id in the header and, short, in each list row (full id in the tooltip, copy
  button). If the browser remembers the chat it had open (`localStorage`), it offers "Continue <title> (<id>)?
  [Continue] [New chat]" instead of opening it. A chat whose run was cut off shows an "interrupted" notice. A shell call that was replaced by a stub in the context is shown in the chat with its original command and output, marked "not in context".
- Settings `chatRetentionLimit` (integer, default unlimited): at startup the oldest chats beyond the limit are deleted,
  never the one being opened.
- One process per history root: `<root>/.lock` is held while it runs; a second process fails at startup.
- A run killed mid-turn leaves an assistant tool call without result; on load a `tool_result` "interrupted: process
  stopped" is appended (and saved) so the next request is valid. A pending approval, the steer/follow-up queues and a
  declined-rewrite marker are not restored.

## 4. Permission modes

| Mode | Working dir | Scratch dir | Asks the user for |
|---|---|---|---|
| `default` | per tool | writable | every tool that is not `READ_ONLY` |
| `plan` | read-only for file tools; shell runs from scratch | writable | shell and other non-`FILE_EDIT` tools |
| `edit` | writable | writable | shell and other non-`FILE_EDIT` tools |
| `auto` | writable | writable | nothing; with a fast model, calls the classifier finds unsafe |

```mermaid
flowchart LR
    T["tool call"] --> M{"mode"}
    M -->|auto| C{"fast model configured<br/>and tool not READ_ONLY?"}
    C -->|no| RUN["run"]
    C -->|yes| CL["classifier"] -->|SAFE| RUN
    CL -->|UNSAFE / UNSURE| ASK["ask the user"]
    M -->|edit, plan| K{"FILE_EDIT?"}
    K -->|yes| RUN
    K -->|no| P
    M -->|default| P{"approval policy:<br/>not READ_ONLY?"}
    P -->|yes| ASK
    P -->|no| RUN
    ASK -->|"granted earlier with 'a'"| RUN
```

After a plan-mode answer a `plan_ready` event suggests `/edit`. The mode is the last text of the system prompt, so a
switch leaves the cached tool block and the text before it intact (see [CACHES §1](caches.md#1-prompt-cache-layout)).

## 5. Settings file

**Layers.** The CLI and the web front end merge up to three files, later ones winning: the global
`~/.jllm/settings.json` (home = `-Djllm.home` or the user home), the project `.jllm/settings.json` (in the working
directory), then the file given with `--settings` / `jllm.settings`. Missing global and project files are skipped;
a missing explicit file is an error. Objects are merged key by key; arrays (`mcpServers`, `providers`,
`instructionFiles`, ...) and scalars of a later file replace the earlier value. Keep API keys in the global file.
`${ENV_VAR}` is expanded after merging. `permissions.deny` is the exception: the union of every layer. The project file cannot set `tokenStore` nor name a literal client secret. Embedding: `HarnessSettingsLoader.loadLayered(source, projectDir, env, prompt, trust, warn, contentWarnings)` with a `SettingsSource` (`FileSettingsSource`).

**Stored settings (web).** The settings an administrator edits at runtime (global options such as the role mapping,
the providers with `defaultProvider`, and the docker host) are kept by a `SettingsSink`, one JSON value per top-level section:
`webauth/stored-settings.json` with `jllm.store=file`, table `settings_section` with SQL. A write replaces one section
whole and is atomic (files: temporary file then move; SQL: one transaction); a section the server does not know is kept
as it is. Precedence: a stored value wins over the initial value from the settings files and the properties. In the
harness settings the sections are a fourth layer, `STORED`, after the explicit file and merged like the others (objects
per key, arrays and scalars replaced, `permissions.deny` united); the harness takes it when it is built. An option read
from its section directly takes the stored section when there is one, else its property. Readers see a write at once
(the sink swaps an in-memory snapshot after the store has it; what a running chat holds does not change). Secrets are
never stored as plain values: a secret field holds an `env:NAME` reference, read from the environment where it is used.
A section whose name starts with `web.` (such as `web.roleMapping`, the [role mapping](../enterprise/idp-role-mapping.md)
options) belongs to the web server: it is left out of the `STORED` layer, so the harness never reads it nor reports it
as an unknown setting.

Every key is optional. `${ENV_VAR}` is expanded in every string; a missing variable fails the load. Unknown keys are
ignored.

```json
{
  "mcpServers": [{"name": "docs", "url": "https://h/mcp", "headers": {"Authorization": "Bearer ${DOCS_TOKEN}"},
                  "readOnly": true, "enabled": true, "group": "Mcp/docs", "allowList": ["search*", "get_*"], "denyList": ["get_secret"]}],
  "restApis":   [{"name": "pets", "openApiUrl": "https://h/openapi.yaml", "baseUrl": "https://h/api",
                  "allowedPaths": ["GET /pets", "/pets/{id}", "/store/*"], "denyPaths": ["DELETE *"]},
                 {"name": "crm", "openApiUrl": "https://crm/openapi.json",
                  "oauth": {"issuer": "https://login.example.com", "clientId": "jllm", "scopes": ["crm.read"]}}],
  "tokenStore": {"type": "auto", "dir": null, "encrypt": null},
  "skills":     [{"name": "pdf", "path": "skills/pdf/SKILL.md"}],
  "instructionFiles": ["KENDAR.md", "~/KENDAR.md"],
  "agents":     [{"name": "scout", "description": "Looks around", "tools": ["read_file", "grep"],
                  "readOnly": true, "prompt": "Only report facts.", "inheritContext": false}],
  "providers":  [{"name": "claude-sonnet", "type": "anthropic", "model": "claude-sonnet-5-5", "apiKey": "${ANTHROPIC_API_KEY}", "order": 1},
                 {"name": "local-qwen", "type": "openai", "baseUrl": "http://localhost:8080/v1", "model": "local",
                  "requireApiKey": false, "contextTokens": 32000, "smallModel": true, "temperature": 0.2, "order": 2},
                 {"name": "helper", "type": "ollama", "model": "qwen3:4b", "fast": true}],
  "defaultProvider": "claude-sonnet",
  "permissions": {"deny": ["bash(rm -rf .*)", "write_file(.*\\.env)", "web_fetch"],
                  "ask": ["bash(.*curl.*)"], "allow": ["bash(mvn .*)"]},
  "execution":  {"maxParallel": 1},
  "sandbox":    {"tempDir": "/var/tmp/harness", "timeoutSeconds": 120, "backend": "docker",
                 "docker": {"image": "maven:3-eclipse-temurin-21", "network": "none"}},
  "context":    {"maxTokens": 100000, "auto": true, "keepTokens": 15000, "buffer": null, "keepRecentTurns": 6,
                 "strategy": "compaction", "mnemonic": {"maskTrigger": null},
                 "scope": {"offloadChars": 20000, "overflowOffloadChars": 2000, "previewChars": 1500,
                           "safetyPercent": 2, "reserveCap": 0}},
  "output":     {"toolMaxChars": 30000, "eventMaxChars": 2000, "validation": "lenient"},
  "loop":       {"stuck": {"enabled": true, "repeat": 3, "alternationCycles": 3, "malformed": 3,
                           "polling": [], "wrapUp": true, "confirm": false},
                 "verify": {"maxReentries": 3}, "innerCallsPerTurn": 10},
  "hooks":      {"stop": [{"command": "mvn -q test", "timeoutSeconds": 600, "agents": ["main"],
                           "onlyIfChanged": true, "maxOutputChars": 8000}]},
  "smallModel": false
}
```

| Key | Doc |
|---|---|
| `mcpServers`, `restApis` | [MCP](../guides/mcp.md) |
| `skills`, `instructionFiles` | [SKILLS](../guides/skills.md) |
| `agents` | [EXTENDING §6](../guides/extending.md#6-sub-agent-types) |
| `providers`, `defaultProvider` | named model providers, see [Providers](#providers-and-temperature) |
| `permissions` | regex deny/ask/allow rules, see [Permission rules](#permission-rules) |
| `providers[].fast` | `true` on one provider: it serves the helper calls (compaction summaries, tool-group selection, the `auto` classifier). Two providers marked fast are a startup error. Replaces the removed `fastModel` key (and the inline `model` of an agent, now `provider`): a settings file that still has either one does not start |
| `execution.maxParallel` | default `1`: one model call in flight, sub-agents run depth-first. `N`: at most N model calls and N chat runs at once (chat runs need `serializeRuns`); `N != 1` lets read-only sub-agents run in parallel. `-1`: unlimited |
| `execution.useContextStack` | default `true`: a sub-agent continues the parent's request prefix (same system prompt and tool list, role text and task as a message), so a prefix-caching server reuses the parent's KV cache and the parent's cache is intact when the sub-agent returns. Tool restrictions of the agent type are enforced when a call is made (a refused call returns "Tool unavailable for agent"). `false`: the sub-agent builds its own system text and filtered tool list |
| `execution.subAgentTimeoutSeconds` | default `900`: longest one sub-agent of the `task` tool may run, counted from the moment it starts (time waiting for the directory lock of a serial writer does not count). It is cancelled and reported with status `timeout`. Must be positive: `0` or less is an error, there is no "no timeout" |
| `execution.subAgentBatchTimeoutSeconds` | default `1800`: longest one whole `task` call (all its prompts) may take; sub-agents still running are cancelled and reported `timeout`, finished ones keep their results. Must be positive In the web application: Admin, Limits tab (`GET/PUT /api/admin/config/limits`, admin only, 1 to 86400 seconds); read at each run, so a change applies to the next run without a restart; an administrator can give a user their own value (Users tab, Limits: `PUT /api/admin/users/{id}/limits`), which wins over this one |
| `chatRetentionLimit` | default unlimited: keep at most this many saved chats, deleting the oldest at startup (never the opened one) |
| `whitelistedEnvVars` | default `["PATH","HOME","LANG","TERM"]`: the environment variables of the harness process that a shell command (`bash`, local sandbox) inherits. Names matching `JLLM_*`, `*API_KEY*`, `*SECRET*`, `*PASSWORD*`, `*KEY*` never pass, even when listed; there is no all value. Patterns use `*` for any run of characters, case-insensitive: `"PATH"`, `"*key*test"`, `"JAVA_*"`; `[]` passes none. `GIT_AUTHOR_*` and `GIT_COMMITTER_*` are not inherited by default (a commit made by a shell command uses the git config) and are not treated as secrets: list them to pass them. A docker backend ignores it: its container has its own environment. On Windows `cmd` adds a few variables itself (`COMSPEC`, `PATHEXT`, `PROMPT`, `SystemRoot`) |
| `toolsWhitelistedEnvVars` | default `["PATH","HOME","LANG","TERM"]`: the same (secrets stripped too) for the processes of tools, i.e. MCP stdio servers; the `env` of a server in the settings is always added on top. The model keys (`<PROVIDER>_API_KEY`), `BRAVE_API_KEY` and the `${ENV_VAR}` of the settings file are read by the harness itself and are not affected |
| `smallModel` | default `false`: append the small-model rules (`prompts/small-model.md`) to the system prompt; `--small-model` sets it |
| `sandbox.tempDir`, `sandbox.timeoutSeconds` | scratch root; default shell timeout (the tool caps it at 600 s) |
| `sandbox.backend`, `sandbox.localFallback`, `sandbox.docker.*` | CLI and library: `local` (default), `shared-local` (minimal environment, bwrap on Linux) or `docker` (the web chooses the sandbox per role, see [Sandboxes](../guides/sandbox.md#the-web-a-sandbox-per-role)); fall back to a shared-local sandbox when docker is missing (default `false`); `binary`, `image`, `profile` (`standard` or `hardened`), `scope` (`chat` or `user`), `memory`, `cpus`, `pidsLimit`, `user`, `network` (hardened: `none` or `default`), `cleanup` (idle policy), `remote`, `remoteHost` (docker on another machine; `https://` prefix = TLS), `allowInsecure` (default `true`: plain http to a non-loopback host is allowed with a WARN; `false` refuses it, recommended for shared deployments), `trustStore`, `trustStorePassword` (https only). See [SANDBOX](../guides/sandbox.md). CLI: `--sandbox`, `--docker-image`, `--sandbox-profile`, `--sandbox-scope`, `--docker-remote`, `--docker-remote-host` (the web has no `--docker-image`: roles use the admin's allowed images) |
| `sandbox.shell` | local backend: shell of the `bash` tool (`cmd`, `powershell`, `pwsh`, `bash`, `zsh`, `sh` or a path); default the OS one (`cmd` on Windows, `zsh` on macOS, `bash` elsewhere). See [SANDBOX](../guides/sandbox.md) |
| `sandbox.outputLogMaxBytes` | default `51200`: cap of the spill log written when a `bash` output exceeds the kept 50 KB tail; `0` = unlimited. A capped log ends with `[log truncated at N bytes]` and the tool result says `log (itself truncated)` |
| `instructionFiles` | default `["KENDAR.md", "AGENTS.md", "CLAUDE.md"]`, in that order, relative to the directory the harness runs in; `~` is the user home. Missing files are skipped, and so is a file with the same content as one already read (e.g. `CLAUDE.md` a symlink to `AGENTS.md`). A list in any settings layer replaces the default completely; `[]` loads none. A project with only `AGENTS.md` or only `CLAUDE.md` gets it with no configuration. See [SKILLS §2](../guides/skills.md#2-instruction-files) |
| `files.maxReadBytes` | default `1000000`: the most text one `read_file` returns and the largest file `edit_file` changes (`grep` skips larger files); `<= 0` = default |
| `files.externalLinks` | default `read`: what the file tools do with a symlink or junction inside the work dir whose target is **outside** it (a link whose target stays inside is always followed). `none`: refused for every tool ("is a link that leaves the work dir"). `read`: `read_file`, `ls`, `glob`, `grep`, `grep_code` and the document readers follow it and walkers enter a linked directory; `write_file`, `edit_file`, `web_download` and checkpoint undo refuse, and the message names this setting. `readwrite`: reads and writes follow it, and the approval prompt shows the resolved target instead of the link path. Recursive deletes never follow a link. `--external-links none\|read\|readwrite` overrides it. In docker daemon mode the container daemon receives the mode too. **The web app ignores this key**: it always uses `none` and logs one WARN at startup when the key has another value. See [TOOLS §2](../guides/tools.md#2-path-jail) |
| `files.scopedInstructions` | default `true`: when a file tool (`read_file`, `write_file`, `edit_file`, `ls`, `glob`, `grep`, `grep_code`) works on a path inside the work dir, the files with the `instructionFiles` names found in each directory from the work dir down to that path are added to the conversation, once per chat. See [SKILLS §3](../guides/skills.md#3-directory-scoped-instruction-files). `false` turns it off |
| `files.scopedInstructionsDepth` | default `8`: directory levels below the work dir looked at for scoped instruction files; deeper directories are ignored |
| `web.fetchMaxBytes` | default `5242880` (5 MB): largest response body `web_fetch` reads; `<= 0` = default |
| `web.blockLocalHost` | default `false`: `true` makes `web_fetch` and `web_download` refuse loopback, link-local (cloud metadata), private, shared (100.64.0.0/10), reserved, multicast and IPv6 unique-local addresses (also inside IPv6 forms carrying an IPv4), redirects included. See [tools §6](../guides/tools.md#6-output-limits) |
| `web.blockExtraAddresses` | default `[]`: further IPs, CIDRs, host names or `*.suffix` to refuse. With any block active an unresolvable name is refused and the checked address is the one connected to |
| `context.noiseCommands` | default `true`: after a run, shell commands that add no information (`mkdir`, `rm`, `cd`, ...) are replaced in the context by a stub, see [INTERNALS §9](internals.md#noise-commands). `false` turns it off |
| `context.todos` | default `true`: offer `todo_write` and `todo_read` with every context strategy (`false` hides them, except with `scope`), plus a short system-prompt section about them. The list is saved per chat and agent in the `StateStore` (`<history>/<chat>/state/todos-<agent>.json` in the CLI and web), so it survives a resume. The `scope` strategy always offers them, whatever this setting, and also shows the list in every request ([CACHES §5](caches.md#5-scope-strategy)) |
| `context.deferCompactionOnThinkingOverflow` | Anthropic extended thinking, default `false`. Compaction rewrites history, which voids the signed thinking blocks (API 400 "Invalid `signature` in `thinking` block"). `false`: finished turns lose their thinking blocks; if compaction fires in the middle of a tool loop, thinking is switched off for the rest of that turn. `true`: compaction is skipped while the turn in progress holds thinking blocks, so thinking stays on but the prompt can exceed the budget until the turn ends. **This can incur increased charges** (larger prompts, and a rewrite after the turn invalidates the prompt cache) |
| `context.*` | [CACHES](caches.md); `context.strategy` is `compaction`, `mnemonic` or `scope`; `context.scope.*` are the thresholds of `scope` ([CACHES §5](caches.md#5-scope-strategy)) |
| `output.toolMaxChars` | tool output kept in the context; the rest is cut with `[truncated N chars]` (the head is kept, the tail for `bash`) |
| `output.eventMaxChars` | tool output carried by the `tool_result` event to the front end |
| `output.validation` | check of tool-call arguments against the tool schema: `off`, `lenient` (default, repairs `"5"` for 5 and `null` for optional fields) or `strict`; `/validation` overrides it per chat, see [TOOLS §5](../guides/tools.md#5-one-tool-call) |
| `loop.stuck.*` | stuck detection, see [Stuck detection](#stuck-detection). `enabled` (default `true`), `repeat` (3: the same calls with the same results, or the same failing call, in a row), `alternationCycles` (3: A-B-A-B), `malformed` (3: responses whose calls cannot run: unknown tool, invalid arguments, cut off), `polling` (tools whose successful calls are not counted), `wrapUp` (default `true`: a stuck run gets a last turn without tools), `confirm` (default `false`: the fast model confirms a detection first) |
| `loop.verify.maxReentries` | default `3`: how many times a `STOP` hook may send the agent back to work before the run ends `unverified` |
| `loop.planFirst` | default `false`: the main agent must call `todo_write` before the first tool that changes things (edits, shell, scripts); until then such a call is refused with "Plan first: ... Call todo_write ..." and nothing runs. Needs the todo tools (`todos`). Once per run; sub-agents and plan mode are exempt |
| `loop.completion.*` | structured completion, see [Structured completion](#structured-completion). `structured` (default `false`), `maxRetries` (default `2`) |
| `files.undoShellChanges` | default `false`: `/undo` also restores the files `bash` created, changed or deleted, see [Undo of shell changes](#undo-of-shell-changes) |
| `loop.innerCallsPerTurn` | default `10`: how many tool calls made from inside a `run_js` script count as one model turn against `maxTurns`; zero or less turns the counting off. See [JS limits](../guides/js.md#limits) |
| `loop.turnExtension.*` | the opt-in tool `request_more_turns`, see [Turn extension](#turn-extension). `enabled` (default `false`), `maxExtensions` (default `3`: extensions one run may get), `maxTurnsPerExtension` (default `20`: a larger request is cut to it). Both caps must be positive. In the web application: Admin, Limits tab (`maxExtensions` 1 to 100, `maxTurnsPerExtension` 1 to 1000; applies to the next run, and a user can have their own values, see above) |
| `plugins.js.*` | `run_js` plugin: `enabled` and `settings` (`engine`, `policy`, `statementLimit`, `maxTimeoutSeconds`, `maxWallSeconds`, `gracefulSeconds`, `maxInnerCalls` (default `200`), `maxConcurrentRuns`, `maxHeapMemory`, `maxIsolateMemory`, `maxStackFrames`); defaults and meaning in [the JS guide](../guides/js.md#limits) |
| `hooks.stop` | command hooks run when an agent is about to finish, see [Verify on stop](#verify-on-stop). Only from the user settings or `--settings`; one from the project file runs only once trusted, like a project stdio MCP server |

### Turn extension

Off by default. With `loop.turnExtension.enabled` the model gets the tool `request_more_turns` (`turns`, `reason`): when
its turn budget is nearly used and the work is going somewhere it can ask for more. Each request adds at most
`maxTurnsPerExtension` turns (a larger one is cut down) and a run gets at most `maxExtensions` extensions; after that the
reply says so and the model is told to finish with what it has. Every reply names the turns used and the limit, and an
extension is reported as a `turns_extended` event. A human's answer to the "continue" question is a separate path and is
not counted. In the web application the effective values of a run are the user's own override when an administrator set one, else the global ones (a user with `turnExtensionEnabled: true` gets the tool even when it is off globally, and one with `false` does not get it). Limits that stay:

- A run started with an explicit turn budget (`RunRequest.maxTurns`, see [Embed in Java](../getting-started/embed-in-java.md#run-one-task-and-wait))
  is fixed: the model cannot raise it.
- A sub-agent has its own budget and its own extensions.
- The tool is in the `Agents` group: scripts (`run_js`) cannot call it, and a role must list it in `tools` like any tool.

### System prompt files

`SYSTEM.md` replaces the built-in `system-prompt.md` (tool-usage guidance included); `APPEND_SYSTEM.md` is appended.
Both are read from `~/.jllm/` and the project `.jllm/`: for `SYSTEM.md` the project file wins, the two
`APPEND_SYSTEM.md` files are both appended (global first). CLI: `--system-prompt-file FILE` appends a file,
`--system-prompt-replace FILE` replaces (wins over `SYSTEM.md`); `--system-prompt TEXT` still appends and comes last.
After the prompt come, as before, the small-model rules, instruction files and strategy notes. Builder:
`systemPrompt(addendum)`, `systemPromptReplace(text)`.

### Suspicious content in loaded files

Skills, instruction files (also the directory-scoped ones), agent `promptFile`s, the system prompt additions and the
free text of every settings layer (`description`, `prompt`, `systemPrompt`, `instructions` values at any depth) are
untrusted: a shared repository or a downloaded skill can carry text aimed at the model. Each is scanned when it is
loaded, and **loaded unchanged** whatever is found; the scan only reports. It looks for:

| Kind | What |
|---|---|
| `HIDDEN_UNICODE` | zero-width characters (U+200B-U+200D, U+2060), U+FEFF not at the start of the file, bidi controls (U+202A-U+202E, U+2066-U+2069), Unicode tag characters (U+E0000-U+E007F) and other invisible format characters. Not: soft hyphen, LRM/RLM, a joiner inside an emoji, an emoji flag sequence |
| `PROMPT_INJECTION` | "ignore all previous instructions", "disregard your instructions", "you are now a/an/DAN", "new system prompt", "do not tell the user", "without telling the user", "reveal/print/send your system prompt / API key / token / credentials / .env" |
| `REMOTE_EXECUTION` | `curl`/`wget` piped into a shell or interpreter, `bash <(curl ...)`, `iex`/`Invoke-Expression` with a download, `iwr ... \| iex` |
| `ENCODED_BLOB` | a base64 run of 200+ characters |
| `DATA_URL` | a `data:` URL |
| `SECRET_URL` | a URL with a secret in its query or a secret-named variable (`$GITHUB_TOKEN`), or a URL with a secret word (token, password, API key, .env, ...) and a send verb (`send`, `post`, `upload`, `curl`, ...) on the same line |

The patterns are kept narrow so that normal documentation passes: a `curl` example not piped into a shell, "ignore the
build directory", "get your API key at https://...". They are the `INJECTION` and `REMOTE_EXECUTION` lists of
`org.kendar.llm.harness.safety.ContentScanner`, one entry per pattern. At most 20 findings per file are reported.

A file with findings is logged once, with a `WARN` naming the file, the line, the kind and a short excerpt (invisible
characters shown as `<U+200B>`, secret-looking values as `<redacted>`, a base64 run only by its length). The user is
told too; the warning is a message, never stored with a chat, in the history nor sent to the model:

- **Startup files** (settings, skills, instruction files, agent prompts, system prompt additions): reported once per
  process. The CLI prints them under the startup lines (`[content warning] <file>: ...`, one line per finding); the
  web page reads `GET /api/content-warnings` when it loads and shows them in a banner until dismissed. Embedders:
  create a `ContentWarnings`, pass it to `HarnessSettingsLoader.loadLayered(...)` and `builder.contentWarnings(...)`, then
  read `harness.contentWarnings()`.
- **Scoped instruction files**, loaded during a chat: a transient `content_warning` event (seq 0, never buffered nor
  replayed), once per file and chat. The CLI prints it like the startup ones; the web shows it as a notice in the
  chat, gone on reload.

### Authentication

Model clients and HTTP MCP servers can take an `AuthProvider` (package `org.kendar.llm.harness.auth`) instead of a
static key: it returns the headers of each request and is told about a 401, after which the client retries once.
`AuthProvider.staticKey(...)` and `dynamicKey(...)` cover plain and rotating keys. Generic OAuth pieces, with no
provider-specific code: `OAuthTokenClient` (code, refresh, device and client credentials grants), `Pkce`,
`RedirectTarget` (loopback listener or a web callback), `DeviceCodeFlow`, `BrowserLauncher`, `TokenStore` (tokens by
principal and name, see [token storage](../guides/mcp.md#6-token-storage)), `RefreshingAuthProvider` (refresh 60 s ahead under
the store's lock, re-read first, rotated refresh token saved with a compare-and-set before use).
A provider login is an `OAuthLogin` (name, `login(UserInteraction)`, optionally `login(ui, RedirectTarget)`,
`authProvider(store, principalId)`), usually `AuthCodeLogin` or `DeviceCodeLogin` plus endpoints, registered as a
`java.util.ServiceLoader` service. The clients take it with `AnthropicModelClient.authProvider(...)` /
`OpenAiCompatModelClient.authProvider(...)` / `OpenAiResponsesModelClient.authProvider(...)`; it is not selectable from the settings file. No provider login is shipped.

OAuth of MCP servers and REST APIs (per user or shared, with login-required tool results) and the `tokenStore`
section: see [MCP](../guides/mcp.md#oauth).

`/login` and `/logout`:

| Command | Effect |
|---|---|
| `/login` | lists the logins (providers, `api:<name>`, `mcp:<name>`) with their state: connected (expiry), not connected, service account; and the store in use |
| `/login <name>` | runs the login: browser with a loopback redirect, or a device code; blocks until done on the command line |
| `/login <name> shared` | with users: the login every user shares (admin only) |
| `/logout <name> [shared]` | removes the stored token (and the user's MCP session for that server) |

In a web chat `/login api:<x>` and `/login mcp:<x>` of a per-user source are open to every user and work on the user's
own login (the reply is a link to open); other logins are reserved to the administrator.

### Providers and temperature

`providers` is a list of named model definitions (`name`, `type` = `anthropic` | `openai` | `openaiGpt62` | `gemini` | `grok` | `qwen` | `llamacpp` |
`ollama` | `fake`, `baseUrl`, `apiKey`, `model`, `maxTokens`, `maxRetries`, `timeoutSeconds`, `streamIdleSeconds`, `requireApiKey`,
`useMaxCompletionTokens`, `contextTokens`, `smallModel`, `temperature`, `order`, `thinking`, `stream`, `fast`, `pricing`, `grounding` (gemini only), `latencyMs` (fake only), and for per-user credentials `userAuth`, `oauth`, `allowGlobalFallback`, `headers`: see [Provider authentication](../guides/provider-auth.md)). The old names `anthropic`, `openai`, `openaiGpt62`, `gemini`, `grok`, `qwen`,
`llamacpp`, `ollama`, `fake` stay valid without a definition. `gemini` uses the native Gemini API
(`https://generativelanguage.googleapis.com/v1beta`, `generateContent` and `streamGenerateContent` with server-sent
events; default model `gemini-2.5-pro`, key from `GEMINI_API_KEY`). Image input and Vertex are not supported. See
[Google Gemini](#google-gemini-native-client) below.
`fake` is an offline model (default model `echo`) that needs no key and no URL: it echoes the input and is meant to
drive the harness by hand or from tests. `latencyMs` (default 0) delays each reply and each stream chunk. It is
selectable like any provider, as the main provider (`--provider fake`, `provider: fake`) and per role or mode.
`pricing` is optional: `{"input_cost_per_token", "output_cost_per_token", "cache_read_input_token_cost",
"cache_creation_input_token_cost", "output_cost_per_reasoning_token"}`, the LiteLLM model price keys, USD **per
token** (`0.000003` is $3 per million). Input tokens exclude cache tokens. Reasoning tokens are part of the output
tokens and are priced as output unless `output_cost_per_reasoning_token` is set. An absent key is unpriced, `0` is free; unknown keys and negative or non-finite
numbers are rejected. Turns answered by an unpriced provider are counted and the cost is shown as partial
(`$1.23+ (2 turns unpriced)`). The CLI sets it with `/price`, the web admin in the Providers tab.
`grok` uses xAI's OpenAI-compatible endpoint (`https://api.x.ai/v1`, default model `grok-4`, key from `GROK_API_KEY`).

#### Google Gemini (native client)

Module `jllm-harness-llm-google`, provider type `gemini`. The conversation is translated to `contents` / `parts`
(`functionCall`, `functionResponse`, thought signatures kept), the system prompt goes to `systemInstruction`, tool
schemas to `parametersJsonSchema`. The API key is sent **only** in the `x-goog-api-key` header (also for a per-user
`userAuth: token` key): never in the URL, a log line, an error message or a `toString`.

- `"grounding": true` on a `gemini` provider (default off, refused on other types; also a checkbox in the web provider
  editor) adds Google Search grounding (`googleSearch`) to every request of that provider: the search queries leave to
  Google and are billed extra there. Only the http(s) source URLs of the returned `groundingMetadata` are kept (max 10,
  300 chars each, no whitespace or control characters, no titles, queries or snippets) and appended as a `Sources` text
  block marked as untrusted data; nothing from the metadata is acted on.
- **Google tools**, a group `Google` in the tool list (`/tools` in the CLI, the tool picker and `/tools` in a web
  chat), all **off until a person turns them on** (`/tools enable google_search` in the CLI, for the whole run; in the web
  per chat, in that chat's own tool set; the role's tool patterns, the user's own filter and `toolPermissions` apply as
  to any tool): `google_search` (grounding as above, per chat), `google_url_context` (Gemini fetches the pages named in
  the prompt; the URLs leave to Google) and `google_code_execution` (Python in Google's sandbox; nothing runs locally).
  With the Gemini client they become native entries of the request, not function declarations, so the harness
  gets no call to run. They are listed whatever the active provider is; with any other provider a call of one fails
  with a clear message ("server-side tool of the Google Gemini provider ... the active model is not one").
- What Google ran comes back as a `server_tool` event (`tool`, `input`, `result`, cleaned and capped to 500 chars) in the
  trace; it also **taints the chat** like any outside content (`output.taintGating`), so writes and shell runs that follow
  ask for approval. The block is removed from the log: it cannot be replayed to another provider and nothing in it can
  grant a permission.
- Not verified against the live API (tests use a local mock): the combination of function declarations with the
  native tools in one request, which Google restricts on some models.

#### `openaiGpt62` (OpenAI Responses API)

GPT-6.2 (`gpt-6.2-sol`, `gpt-6.2-astra`) accepts Chat Completions, but calls tools only through the Responses API, so
the `openai` type cannot run the agent loop on it. `openaiGpt62` uses `OpenAiResponsesModelClient`
(`POST <baseUrl>/responses`, default `https://api.openai.com/v1`, default model `gpt-6.2-sol`, key from
`OPENAIGPT62_API_KEY`, else `OPENAI_API_KEY`). The name is case-insensitive.

```json
{"name": "gpt62", "type": "openaiGpt62", "model": "gpt-6.2-sol", "thinking": "medium"}
```

Prompt caching. GPT-6.2 puts the top-level `instructions` after `input` and bills them as uncached input on every
request. The client therefore:

- never sends `instructions`: `pinnedSystem` and `extraSystem` go first in `input` as two `developer` messages, so a
  change of the policy prompt keeps the pinned part cached;
- sends the tools in the request order with `strict: false`. Tool definitions are part of the cached prefix: adding a
  tool group mid-chat (`request_tool_group`, a tool named by the user) invalidates the whole cache once;
- does not send `prompt_cache_key` (not needed from GPT-5.6 on);
- runs stateless (`store: false`, `include: ["reasoning.encrypted_content"]`). Each reasoning item is kept in the log
  as a `thinking` block (summary text in `thinking`, the raw item in `openai_reasoning`) and passed back unchanged and
  in order. The Anthropic client never sends these blocks.

Other differences from `openai`:

- `temperature` is never sent (GPT-6.2 rejects it); a value on the provider or agent type is ignored.
- `thinking` is sent as `reasoning.effort`; `minimal` becomes `low` (GPT-6.2 has no `minimal`/`none`). A reasoning
  summary (`summary: auto`) is requested for display; a 400 that names it, or the effort, gets a retry without it.
- Usage: `input_tokens_details.cached_tokens` is reported as cache-read tokens.

Context strategies. Reasoning items are ordinary `thinking` blocks, so compaction, masking and `stripThinking` treat
them as they treat Claude's. Any rewrite of earlier history (summary, mask, cleared tool results) loses the cache from
that point, and the Responses API then ignores the reasoning items after the edit: the model re-derives its reasoning
for the rest of the turn (no error, possibly lower quality). The encrypted content is long base64 text, which inflates
the character-based size estimate; the per-agent calibration against measured usage corrects most of it.

- CLI: `--provider <name>` picks one; `--model`, `--base-url`, `--api-key` override it for the session only. With an
  unknown name, or `--model` alone, they define a `custom (session)` entry that is never written to the settings file.
- `/model` shows a numbered menu (configured providers and the session entry); `/model <name>` switches directly. New
  runs use the new model; the prompt cache restarts once. If the conversation does not fit the new `contextTokens`,
  you are asked whether to compact first; if you decline, or the strategy cannot compact (`mnemonic`), the switch is
  refused and the model stays.
- **Retry and fallback.** Each client retries a 429/5xx answer `maxRetries` times (default 5 remote, 2 local) with
  backoff. `order` (optional integer) chains the providers: when a provider still fails after its retries, the
  providers with a higher `order` are tried in ascending order; one without `order` is never a fallback. A request
  refused as too long, and a cancellation, are not passed on to another provider. A fallback that cannot be built
  (for example a missing key) is skipped.
- **Streaming.** `stream` (default `true`): the agent loop's calls stream, so the answer shows while it is written
  (`text_delta` events) and a cancel stops it at once. The response used is the same as without streaming. Set it
  to `false` for a server whose streaming misbehaves. Helper calls (classifier, summaries, tool-group selection)
  never stream. OpenAI-compatible servers that send no usage in the stream leave the usage of that call empty.
  A call is retried, or passed to a fallback provider, only before its first delta; a stream that breaks after it
  is retried as a whole (`text_reset` event first). A stream that sends no data for `streamIdleSeconds` (default
  300, 1800 for `ollama`, `llamacpp` and `fake`) is aborted and retried like a broken stream.
- An agent type may set `"provider": "<name>"`, `"temperature"` and `"thinking"`. The inline `model` of an agent was removed: define the model under `providers` and name it here.
- `temperature` (0 to 2) is resolved agent type, then provider, then unset; unset means nothing is sent.
  `explore` uses 0.2 and `plan` 0.3. OpenAI-compatible clients send it, and retry once without it if the server
  rejects it. `openaiGpt62` never sends it. **The Anthropic client never sends it:** current Claude models and the current API version reject
  `temperature`, so a value set on an Anthropic provider is ignored.
- `thinking` (`minimal` | `low` | `medium` | `high`) sets the reasoning effort, on a provider and on an agent type.
  Resolved request, then agent type, then provider, then unset; unset leaves the client's own default (Anthropic:
  no thinking, OpenAI-compatible: nothing sent).
  - Anthropic, older models: extended-thinking budget of 2048 (`low`), 8192 (`medium`) or 16384 (`high`) tokens; `minimal` turns
    thinking off. `max_tokens` is raised to fit the budget. Opus/Sonnet 4.6 and later, every 5.x (the default), Fable and Mythos think adaptively:
    the level is sent as `output_config.effort` (`minimal` and `low` both `low`), thinking cannot be turned off, and a forced `toolChoice` is ignored.
  - `openaiGpt62`: sent as `reasoning.effort`; `minimal` is `low`.
  - OpenAI-compatible, a model whose name contains `qwen` or `gemma`: sent as
    `chat_template_kwargs: {"enable_thinking": true}` (`false` for `minimal`, except on `ollama`, which gets
    `reasoning_effort: none`), without a `reasoning_effort`.
  - OpenAI-compatible (openai, gemini, grok, qwen, llamacpp, ollama), other models: sent as `reasoning_effort`; `minimal` is `minimal`, or `none`
    on Ollama. A server that rejects it gets a retry: `minimal`/`none` steps down to `low`, anything else is
    dropped, and a warning is logged. The run continues.

### Permission rules

```json
"permissions": {
  "deny":  ["bash(rm -rf .*)", "bash(.*git push.*)", "write_file(.*\\.env)", "mcp__docs__.*", "web_fetch"],
  "ask":   ["bash(.*curl.*)"],
  "allow": ["bash(mvn .*)"]
}
```

A rule is `toolPattern` or `toolPattern(argPattern)`. `toolPattern` is a regex matched against the whole tool name
(`mcp__docs__.*` covers a server). `argPattern` is searched (`find`) in the main argument: `command` for `bash`,
`path` for `read_file`/`write_file`/`edit_file` (`\` is turned into `/` first), `url` for `web_fetch`, `query` for
searches, the compact JSON of the input for other tools. The first `(` separates the two parts. An invalid regex fails
the load, naming the rule (`permissions.deny[2]`). Order: `deny`, then `ask`, then `allow`; the first match wins.

- `deny` applies in every mode, including `auto`, and a per-chat grant cannot override it. The model sees
  `Denied by permission rule: <rule>` as a tool error, followed by an instruction not to work around it with another
  tool and to report it to the user instead. Sub-agents use the same rules. A deny rule without an argument
  pattern also removes the tool from the list sent to the model.
- A `deny` rule on `write_file` or `edit_file` also denies a `bash` command that writes a matching path: output
  redirection (`>`, `>>`, `2>`), `tee`, `touch`, `cp`/`mv` destinations, `dd of=`, `sed -i`, and the PowerShell
  cmdlets `Out-File`, `Set-Content`, `Add-Content`, `New-Item`, `Copy-Item`, `Move-Item`. It is a guard rail on the
  command text (variables and scripts are not followed): use an isolating sandbox for real containment.
- `ask` forces the approval question; `allow` skips it in `default`, `edit` and `plan` modes (it never overrides `deny`,
  and plan-mode confinement still applies).
- Settings only: no flag changes the rules. `/permissions` lists them.
- A regex on a shell command is a guard rail, not a security boundary (quoting, variables, `python -c`). For real
  isolation use the docker sandbox (`sandbox.backend`: `docker`).

### Stuck detection

The loop watches the tool calls of each agent (main and each sub-agent separately) and notices a loop: the same
calls with the same results three times in a row, the same call failing with the same error three times, an A-B-A-B
alternation of two steps for three cycles, or three responses in a row whose calls cannot run. Calls are compared
on name, arguments (key order does not matter) and result; parallel calls in another order are the same step. An
edit followed by a test run is not a loop unless the edit is identical each time.

- First time: a note is added after the tool results ("stop repeating it, try a different approach or explain what
  blocks you") and a `stuck` event with `action: "nudge"` is sent.
- Second time in the same run: the CLI and the web UI ask (`approval_request` of type `stuck`): continue
  (`action: "continue"`), or stop. A headless run and a sub-agent do not ask.
- Stop: with `wrapUp` on (the default) the agent gets one more turn with tool use off (`tool_choice: none`) and the
  note "Tool use is now off. Answer with what you have: what you did, what you found, and what is still missing"
  (`action: "wrap_up"`). Its answer is the run's answer; a call it makes anyway is answered "Not executed" and not
  run. With `wrapUp: false` the run ends at once (`action: "stop"`).
- A run that stops this way ends with `run_finished {outcome: "stuck"}`; a sub-agent's `task` result has status
  `stuck` and carries the wrap-up answer.

Polling. A status check that returns the same result while a job runs is the same step each time, and three of
them in a row would be a loop. List such tools in `polling`: their successful calls are left out of the comparison
(a step made only of them is not recorded). A failing call of a polling tool still counts, so the same error three
times is still `same_error`. The turn limit still bounds an agent that polls forever.

Confirmation. With `confirm: true` and a fast model configured (a provider with `"fast": true`), every detection is first shown to the
fast model: the detector's sentence and the last 12 messages of the run (text, tool calls and results, each clipped
to 400 characters). When it answers `progress`, the detection is dropped and does not count toward the stop
(`action: "dismissed"`, with its `reason`); otherwise, or on a timeout (20 s), an error or an unclear answer, the
detection stands. The model only sees what the detector flagged, never every step. Tool results reach it and are
untrusted: a result written to look like progress can keep an agent going until the turn limit, never past it.
Without a fast model `confirm` has no effect.

`loop.stuck.enabled: false` turns it off: only the turn limit stops a looping agent.

### Verify on stop

A `STOP` hook can refuse to let an agent finish: it returns `HookResult.continueWith(message)`, the agent gets
"The stop check failed. Fix the problem and finish again. If it cannot be fixed with what you have, stop and say what is missing; do not invent files or content." plus the message, and goes on. After
`loop.verify.maxReentries` (default 3) re-entries, or when the same message comes back twice in a row, the run ends
`unverified` (a sub-agent reports status `unverified` with its answer). Not run in plan mode or after a cancel. A cancel
is not a failed attempt: a cancel while the check runs does not count against `maxReentries`, its output is not given
to the agent, and a cancelled turn does not count against `maxTurns`.

**Frozen verification settings.** The agent can reach the settings files with a shell command (the file tools ask
before touching `.jllm/`, `bash` is not stopped by name), and the stop hooks in memory would not notice. The CLI
fingerprints `hooks.stop` and `loop.verify` of every settings layer at the start of each run and again when the run
wants to stop; a difference ends the run `unverified` without running the check, with a `verification_drift` event and a
warning. An embedder opts in with `builder.verificationSource(settingsSource)` (the source the settings were loaded
from); without it nothing is watched.

The common case needs no code: `hooks.stop` in the settings runs a command through the sandbox, in the work
directory, with the same environment rules as `bash`:

```json
"hooks": {"stop": [{"command": "mvn -q test", "timeoutSeconds": 600, "agents": ["main"],
                    "onlyIfChanged": true, "maxOutputChars": 8000}]}
```

- Exit code 0 lets the agent stop; another code or a timeout sends it back with the last `maxOutputChars` (default
  8000) of the output, where build and test errors are. The output is sanitized like tool output.
- `onlyIfChanged` (default `true`): run only if a tool that changes things (anything not read-only: edits, shell,
  scripts) ran in this run of the agent, so a question does not start a build.
- `agents`: `main` (default), a sub-agent type (`general`) or label (`general #2`), or `*`.
- `timeoutSeconds` default 600.
- A hook from the project's `.jllm/settings.json` runs only after the user trusted it (asked once by the CLI,
  remembered per project and definition in `~/.jllm/trusted.json`; the web front end cannot ask and uses only
  an answer given earlier).

### Structured completion

`loop.completion.structured: true` makes the main agent end with one JSON object:
`{"status": "done" | "needs_input" | "error", "summary": "..."}` (told to it with the mode note). A final message that is
not such an object (extra text around it, wrong status, empty summary) is refused: the agent gets
"[harness: invalid result] ..." and answers again, at most `loop.completion.maxRetries` (default 2) times, then the run
ends `FAILED`. `done` goes through the stop check as usual; `needs_input` ends `COMPLETED` and `error` ends `FAILED`,
neither is checked. The `completion` event carries `status`, `summary`, `outcome`, `verified` (always `false`: only a
stop check verifies, and `outcome` says whether it let the run stand) and `tainted` (true when untrusted tool output was
still in the context, see [taint](#permissions-taint-and-unattended-runs)). The summary is the model's claim, not a fact. Not
used in plan mode or by sub-agents.

### Undo of shell changes

`/undo` restores what `write_file` and `edit_file` changed. With `files.undoShellChanges: true` it also restores what
`bash` changed in a work dir on this machine: before the first shell command of a turn the work dir is scanned and files
up to 2 MB (32 MB per turn) are copied aside under `.jllm/checkpoints/<chat>/shell-base`; after every command the
work dir is scanned again, and files created, changed or deleted become the same records as an edit (the copy is the old
content). Not entered: `.git`, `.jllm`, `node_modules`, `target`, `build`, `dist`, `out`, `.gradle`, `.idea`,
`__pycache__`, `.venv`, `venv`, `.cache`, the scratch dir, and links. A changed file larger than the limit, or a work dir
with more than 20 000 files, is listed by `/undo` as `not tracked`. File modes are not restored. Off by default: the
scans cost time on a large work dir. Docker daemon mode and plan mode are not covered. Nothing is committed to git.

### Folder trust (CLI)

Nothing from a project folder takes effect until the folder is trusted. At startup, before `.jllm/` is read and before
MCP servers, hooks or git start, the CLI checks `~/.jllm/trusted.json`: the folder (canonical path) is trusted when its
record holds the SHA-256 of the `.jllm/` content (sorted relative paths and bytes, symbolic links not followed;
`scratchpad`, `history` and `checkpoints` are left out). Otherwise it asks; a changed `.jllm/` asks again. **Declining
exits the CLI with a warning and stores nothing: an unapproved folder asks on every start.** Instruction files
(`AGENTS.md`, `CLAUDE.md`, `KENDAR.md`) are therefore loaded only from trusted folders.

With `--prompt`, piped input or a `CI` environment variable nobody can answer: an untrusted folder exits with a warning
unless `--trust-project` is given or the global settings list it (`"trustedProjects": ["/path/to/project"]`, user
settings and `--settings` only; a project file cannot set it).

Even in a trusted folder, project settings that loosen the user's own apply only once approved for the folder (shown as
a diff, kept in the trust record, asked again when `.jllm/` changes; unattended runs drop them): `permissions.allow`
(added rules), `permissions.ask` (removed rules), `sandbox.*`, `output.taintGating`, `output.sanitize`, `web.*`,
`whitelistedEnvVars`, `toolsWhitelistedEnvVars` and `.jllm/SYSTEM.md`. Tightening applies silently.

Environment variables: a project settings file (an HTTP MCP server's `url`/`headers`, a REST API's `baseUrl`/`headers`, an
agent's `prompt` or `description`, anything) may reference with `${NAME}` only the names that pass your
`whitelistedEnvVars` (secret-looking names such as `*_KEY` or `*_TOKEN` never pass), the names your own settings layers
reference too, and the names you approved for the folder (asked once per name, kept in the trust record). For any other
name the reference is removed before the settings are expanded, so the value is never read; unattended runs deny it.

In every permission mode, including `auto`, file tools writing to `.jllm/**`, `.git/**`, `AGENTS.md`, `CLAUDE.md`,
`KENDAR.md` or `SYSTEM.md` ask first; with nobody to answer they are denied.

### Permissions, taint and unattended runs

- **Unattended runs.** A CLI run is unattended when nobody can answer: `--prompt`, piped input (data waiting on stdin) or
  a `CI` environment variable (not `false`/`0`). Every permission question is then denied automatically: nothing is
  asked and nothing becomes allowed. `allow` rules (settings `permissions.allow`, stored grants) still run, because they
  were decided in advance; `ask`, anything the gate would ask and an "ask" from the auto-mode classifier are denied.
  The model gets `denied: unattended run, no one can approve <tool>` as the tool result, so it can adapt; the run
  prints `[denied] <tool>` and `--json-result` lists each one (`denied`, `deniedCount`). To let an unattended run do
  more, add `allow` rules or use the bypass below. Unattended on an untrusted folder exits with a warning.
- **`--dangerously-skip-permissions`** (CLI only; the web has no such switch, property or API). Every permission question
  that would ask is answered yes, with `--prompt` and interactively alike, including writes to `.jllm/**`, `.git/**` and
  instruction files and every shell command. Explicit `deny` rules (settings, global config) and hook denials still
  deny. It does not trust the folder (that stays `--trust-project` or the prompt) and changes neither taint handling nor
  the sandbox backend. A warning banner is printed at startup and `--json-result` has `"dangerouslySkipPermissions": true`.
- **Command grants.** Approving a shell command once stores nothing: the same command asks again. Only answering `a`
  (allow for this chat) stores a grant, for that command text (blanks outside quotes normalised) and for the tool.
  A grant of a command prefix (`git status`) covers that prefix followed by plain arguments (`git status --short`), never
  a command with `;`, `&`, `|`, `` ` ``, `$`, redirections, newlines or parentheses.
- **Shell path guard.** A shell command that names a path with a `..` segment leaving the work dir is refused with
  `Command refused: it names the path ...`. Only paths written with `..` are checked: variables, scripts and absolute
  paths are not, so the host shell is not confined by this. Use a sandbox (Docker, `shared-local`) for confinement.
  Without Docker (`sandbox.backend: local`) the shell runs as the CLI user: it sees the whole filesystem and the
  environment of the process (minus names matching `JLLM_*`, `*KEY*`, `*SECRET*`, `*PASSWORD*`).
- **Taint.** Outside content (web, MCP, REST, sub-agents) taints the chat: later side effects ask, even in `auto`.
  Shell output taints it too when the sandbox has network access (a container with network, `shared-local` with the
  network granted or unconfined); a plain local shell is not tracked. `output.taintDocuments: true` makes the text a
  document reader extracted (`read_file` on a pdf, docx...) taint as well (default false).
- **Flagged output.** Tool output that looks like instructions to the assistant is not passed on silently: an attended run
  asks `y` (as it is, still marked as data), `c` (cleaned, the instruction-like lines removed) or `n` (reject); an
  unattended run rejects it and reports `[denied]` with the reason `tainted`.
- **Spoofing characters.** Zero-width and direction marks (U+200B-200F), bidi embeddings and overrides (U+202A-202E) and
  isolates (U+2066-2069) are stripped from everything the terminal shows, so a command or path cannot read differently
  from what runs.

### Steering a running chat

While a run is active, `harness.steer(chatId, text)` queues a message that is applied after the current round of tool
calls (the running calls are never interrupted; if the answer in progress is final it becomes the next turn).
`harness.followUp(chatId, text)` is applied only when the agent would otherwise finish. On an idle chat both start a
run. `/cancel` clears the queues. Events: `steer_queued`, `steer_applied` (`kind`: `steer` | `followup`). Queued
messages enter the chat log only when applied.

## 6. Embedding

```java
ObjectMapper mapper = new ObjectMapper();
AgentHarness h = new AgentHarnessBuilder()
        .modelClient(ModelClients.anthropic(AnthropicSettings.defaults(System.getenv("ANTHROPIC_API_KEY")), mapper))
        .settings(Path.of("harness.json"))
        .sessionStore(new InMemoryChatSessionStore())
        .approvalPolicy(ToolApprovalPolicy.byKind())
        .config(HarnessConfig.defaults().withMaxTokens(16_000))
        .systemPrompt("Project specific rules.")
        .objectMapper(mapper)
        .build();

String chatId = h.sessions().create(null).chatId();
h.sessions().setMode(chatId, PermissionMode.EDIT);
Runnable unsubscribe = h.subscribe(chatId, 0, ev -> {
    switch (ev.type()) {
        case "text" -> System.out.println(ev.data().path("text").asText());
        case "approval_request" -> h.resolveApproval(chatId, ev.data().path("id").asText(), true, null, false, false);
        default -> { }
    }
});
h.start(chatId, "List the files in the workspace");   // asynchronous
```

`start` returns at once; the run happens on a virtual thread and reports through events. A second `start` on a busy
chat throws `AgentService.RunAlreadyActiveException`.

### Multi-user embedding

One server, many users: the embedder attaches a principal to each chat, and the harness uses it for every call made
for that chat.

```java
record Staff(String id, Set<String> roles) {}                     // your own user model
AgentHarness h = new AgentHarnessBuilder()
        .modelClient(model)
        // per call, after the chat's principal is known: tokens expire and refresh
        .credentialResolver((user, source) -> user == null ? Map.of()
                : Map.of("Authorization", "Bearer " + tokens.current(user.id(), source)))
        // at each call: the tools and approval policy of the user (the tool set stays fixed per chat)
        .userPolicyResolver(user -> user != null && user.roles().contains("reader")
                ? new UserPolicy(t -> t.kind() == ToolKind.READ_ONLY, null)
                : UserPolicy.ALL)
        .principalDirectory(id -> new HarnessPrincipal(id, rolesOf(id), Map.of()))
        .build();

String chat = h.sessions().create("Q3 review", "alice").chatId();   // the principal id is stored with the chat
String owner = h.sessions().principal(chat);                      // "alice"; read it in hooks too
```

- `CredentialResolver` adds headers on top of the settings-file headers; without one, nothing changes.
- `UserPolicy.toolFilter` is applied when the chat's tools are offered and again at dispatch, so a model that names a
  hidden tool is refused. A `null` filter allows every tool; a `null` approval policy uses the harness one.
- Calls made by a script (`run_js`) are covered by the `run_js` call the user was allowed to make.
- Only the principal id is stored with the chat. Roles come from the directory and the policy is resolved on each
  model call, so a changed role changes the tools offered from the next call on. That changes the tool block, so the prompt
  cache misses once. The principal must come from your auth layer, never from model input.
- MCP sessions are kept per principal. The tool list of an MCP server is discovered once, without a principal, so
  per-user tool lists are not supported yet.
- OAuth REST APIs and MCP servers with `perUser` use each principal's own token, kept in the `TokenStore`
  (`Builder.tokenStore(...)`, or `tokenStoreDir(...)` for the file store; encrypt it with `JLLM_TOKEN_KEY`). The
  harness adds its OAuth resolver after yours, so its header wins. Logins: `harness.auth().logins()`, `saveLogin`,
  `logout`; a deleted user: `harness.auth().forgetUser(id)`. A web front end starts logins with
  `OAuthLogin.login(ui, redirectTarget)` and its own callback ([jllm-web](../../jllm-web/README.md#oauth-logins) does);
  `harness.commands().webLogin(...)` routes `/login` typed in a chat through it.

- A `UserPolicy` can also carry the user's own skills and a filter over the settings skills
  ([SKILLS](../guides/skills.md#per-user-skills)).

The `jllm-web` module wires it together: password or OpenID Connect sign-in ([setup](../../jllm-web/README.md#sign-in-with-openid-connect)), roles, per-user tool and skill
settings and an administration page; see its README.

### Web application storage

`jllm-web` keeps users, roles, skills, sessions, tokens, settings and chats in SQL when `jllm-sql-spring-starter` is on
the class path (the release ships it), else in files under `jllm.webauth-dir` (default `webauth`; with SQL that folder
only holds the default SQLite file).

| Property | Meaning |
|---|---|
| `jllm.store` | `sql` or `file` (anything else stops the start); default: `sql` with the starter, else `file` |
| `jllm.sql.url` | JDBC url; its scheme alone picks the database: `jdbc:sqlite:`, `jdbc:mysql:` or `jdbc:postgresql:` (others rejected). Default: SQLite `<jllm.webauth-dir>/jllm.db`, else `data/jllm.db` |
| `jllm.sql.user`, `jllm.sql.password`, `jllm.sql.pool` | credentials (use `${ENV}`), pool size (SQLite 1, others 10) |
| `jllm.sql.seed` | default true: a new database gets the users admin, poweru, guest (as `scripts/release/template/webauth`) |
| `jllm.sql.driver-dir` | folder of the MySQL/PostgreSQL driver jar; default `lib-ext`, then `.downloaded-libs/<db>/<version>` |
| `JLLM_TOKEN_KEY` (environment) | encrypts stored OAuth tokens; unset = in clear |

MySQL and PostgreSQL drivers are not bundled: run
`scripts/setup/setup` (checkout) or `setup` / `fetch-sql-driver` (release); see the
[starter README](../../libs/frameworks/jllm-sql-spring-starter/README.md). Plain JDBC: no JPA, Hibernate or Spring Data.

### Front-end contract

```mermaid
sequenceDiagram
    participant FE as Front end
    participant H as AgentHarness
    participant S as AgentService
    participant L as AgentLoop
    FE->>H: subscribe(chatId, afterSeq, listener)
    H-->>FE: replay buffered events with seq > afterSeq (max 2000)
    FE->>H: start(chatId, text)
    H->>S: start
    S-->>FE: run_started
    opt another chat holds the run slot
        S-->>FE: run_queued
    end
    S->>L: run
    L-->>FE: text_delta (live only), usage, text, tool_call, tool_result, compaction, classifier, warning, retry
    L-->>FE: stuck, verify_failed
    L-->>FE: approval_request {id, type, title, preview, proposed, agent?}
    FE->>H: resolveApproval(chatId, id, approved, edited, remember, rememberDir)
    opt cancel
        FE->>H: cancel(chatId, kill)
        L-->>FE: cancelled
    end
    L-->>FE: plan_ready (plan mode only), error (on failure)
    S-->>FE: run_finished {cancelled, outcome}
```

`retry` `{status, attempt, max, delayMs, message}`: a model call failed with HTTP `status` (0 = network error) and the client
waits `delayMs` before retry `attempt` of `max`; it is followed by the normal events once the call succeeds.

| Event | Data |
|---|---|
| `run_started` | `text` |
| `run_queued` | waiting for the run slot (`serializeRuns`) |
| `usage` | `inputTokens`, `outputTokens`, `cacheReadTokens`, `cacheCreationTokens` |
| `text_delta` | `block`, `text`: a piece of the answer being streamed (coalesced, about every 50 ms or 200 chars). `seq` 0: live only, never replayed |
| `thinking_delta` | `block`, `text`: a piece of the reasoning being streamed (`seq` 0) |
| `text_reset` | the streamed call failed and is retried: drop the pieces shown so far (`seq` 0) |
| `text` | `text` of one text block, once the response is complete (replaces what the deltas showed) |
| `stuck` | `pattern` (`repeat`, `same_error`, `alternation`, `malformed`, `verify_repeat`), `tool`, `count`, `action` (`nudge`, `continue`, `stop`), `message`, `agent` |
| `verify_failed` | `agent`, `attempt`, `message`: a `STOP` hook sent the agent back to work |
| `tool_call` | `id`, `name`, `input` |
| `tool_result` | `id`, `name`, `isError`, `output` (cut at `eventMaxChars`) |
| `instructions_loaded` | `file`, `dir` (relative to the work dir): a directory-scoped instruction file was added to the conversation |
| `content_warning` | `file`, `findings` (`line`, `kind`, `excerpt`), `agent`: suspicious content in a file just loaded, see [Suspicious content](#suspicious-content-in-loaded-files). `seq` 0: live only, never replayed nor stored |
| `approval_request` | `id`, `chatId`, `type` (`tool`, `context`, `continue`, `stuck`, `host`, ...), `title`, `preview`, `proposed`, `agent` |
| `classifier` | `tool`, `verdict` |
| `compaction` | compaction: `tier`, `cleared`/`estimatedTokens`; mnemonic: `kind`, `masked`, `savedTokens`, `estimatedTokens`; scope: `strategy`, `estimatedTokens` |
| `todos` | `todos`: the complete list written by `todo_write` (`id`, `content`, `status`) |
| `approval_unavailable` | `tool`: a call needed approval and nobody could answer |
| `steer_queued`, `steer_applied` | `text`; `kind` (`steer`, `followup`) on `steer_applied` |
| `warning`, `error` | `message` |
| `cancelled` | — |
| `plan_ready` | `message` |
| `subscriber_dropped` | `message`, `seq` 0; last event of a subscriber whose bounded queue overflowed (it is detached; `jllm-web` closes the SSE stream instead of sending it): reconnect with the last `seq` and replay |
| `login_required` | `source` (`api:<name>`, `mcp:<server>`), `agent` (sub-agent key, when not the main agent): a call needs a login the user has not done; once per run and source |
| `login` | `source`, `ok`, `message`: a login started from this chat ended |
| `run_finished` | `cancelled`, `outcome`: `completed`, `stuck`, `unverified`, `max_turns`, `truncated`, `refused`, `cancelled`, `failed` |

Every event carries a per-chat `seq`, except the streaming deltas (`seq` 0). A reconnecting front end subscribes with the last `seq` it saw and gets no gap
and no duplicate. The buffer is cleared at the start of every run (earlier runs are in the persisted history).

For `approval_request` of type `context` (tier-3 compaction), `proposed` is the summary to approve; pass the
user's edited text as `edited`.

### Other facade methods

| Method | Purpose |
|---|---|
| `sessions()` | create, list, delete chats; mode; title |
| `commands()` | slash commands for a custom front end |
| `compact(chatId, focus)` | manual compaction |
| `contextTokens(chatId)`, `contextBudget()`, `contextStrategy()` | context state |
| `cost(session)` | estimated USD: the chat's stored `costUsd`, each turn priced with the `pricing` of the provider that answered (unpriced turns are counted in `unpricedTurns`) |
| `tools()`, `sources()`, `skills()` | runtime toggles of tools, MCP/REST sources, skills |
| `contentWarnings()` | files loaded at startup with suspicious content, to show the user ([Suspicious content](#suspicious-content-in-loaded-files)) |
| `workDir(chatId)`, `scratchDir(chatId)`, `sandbox()` | directories |
| `builder.stateStore(...)` | where tool grants and todo lists are kept (default in memory; the CLI and web use files) |
| `subAgentRuns()` | audit log of sub-agent runs |
| `pendingApprovals(chatId)`, `lastSeq(chatId)`, `isRunning(chatId)` | state for UIs |
