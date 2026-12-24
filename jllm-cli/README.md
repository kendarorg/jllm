# jllm-cli

Terminal front end for [jllm-harness](../libs/core/jllm-harness/README.md): an interactive chat, or a single `--prompt`, over the
standard tools. Entry point `org.kendar.llm.cli.Main`, packaged as a shaded runnable jar.

![Session with untrusted tool output and inline host and write approvals](../docs/images/chat_cli.png)

## Build and run

```sh
mvn -pl jllm-cli -am package
java -jar jllm-cli/target/jllm-cli-3.1.0-jllm.jar --provider anthropic --mode edit
```

The API key comes from `--api-key` or the `ANTHROPIC_API_KEY` / `OPENAI_API_KEY` / `GROK_API_KEY` / `QWEN_API_KEY` environment variable.
`--api-key ASK_TOKEN` asks for it on startup (hidden on a terminal, one plain line otherwise).

## Flags

```text
Main [--provider anthropic|openai|openaiGpt62|gemini|grok|qwen|llamacpp|ollama] [--model M] [--base-url U] [--thinking minimal|low|medium|high] [--api-key K]
     [--mode default|plan|edit|auto] [--workdir DIR] [--prompt TEXT] [--timeout SECONDS] [--json-result FILE] [--settings FILE] [--system-prompt TEXT] [--system-prompt-file FILE] [--system-prompt-replace FILE]
     [--max-turns N] [--context-tokens TOKENS] [--max-tokens TOKENS] [--temperature N] [--resume prompt|no|CHAT_ID] [--plugin-dir DIR]
     [--context-strategy compaction|mnemonic|scope] [--search-api-key BRAVE_KEY] [--small-model]
     [--sandbox local|docker|none] [--docker-image IMAGE] [--sandbox-scope chat|user] [--sandbox-profile standard|hardened]
     [--docker-remote] [--docker-remote-host ADDRESS]
     [--external-links none|read|readwrite]
     [--sandbox-clean] [--sandbox-clean-all]
```

| Flag | Default | Meaning |
|---|---|---|
| `--provider` | settings `defaultProvider`, else the only configured provider, else asked on a terminal; otherwise an error (exit 64) | a provider name from the settings `providers` list, or a built-in: `anthropic`, `openai`, `openaiGpt62`, `gemini`, `grok`, `qwen`, `llamacpp`, `ollama` |
| `--model` | per provider (`claude-sonnet-5-5`, `gpt-4.1`, `gpt-6.2-sol`, `gemini-2.5-pro`, `grok-4`, `qwen3-coder-plus`, `local`, `llama3.1`) | model name; overrides the named provider for this session only |
| `--base-url` | per provider | endpoint (OpenAI-compatible URLs include `/v1`; `gemini` uses the native API under `/v1beta`) |
| `--api-key` | `<PROVIDER>_API_KEY` env var | `ASK_TOKEN` asks for it on startup |
| `--mode` | `default` | initial [permission mode](../libs/core/jllm-harness/README.md#modes-working-directory-and-scratch-directory) |
| `--workdir` | current directory | project directory; the file tools are confined to it |
| `--prompt` | none | run one turn non-interactively, then exit with the code of its outcome (see [Headless runs](#headless-runs)) |
| `--timeout` | none | with `--prompt`: seconds (whole, positive) after which the run is cancelled; outcome `cancelled`, exit code 4 |
| `--json-result` | none | with `--prompt`: file the run result is written to as JSON, also on failure (see [Headless runs](#headless-runs)) |
| `--settings` | none | harness [settings file](../docs/reference/usage.md#5-settings-file), merged over `~/.jllm/settings.json` and `.jllm/settings.json` |
| `--system-prompt` | none | text appended to the built-in system prompt |
| `--system-prompt-file` | none | file appended to the system prompt |
| `--system-prompt-replace` | none | file that replaces the built-in system prompt; also `SYSTEM.md` / `APPEND_SYSTEM.md` in `~/.jllm/` and `.jllm/` (see [USAGE](../docs/reference/usage.md#system-prompt-files)) |
| `--max-turns` | 40 (0 or less: default) | model calls per user turn |
| `--context-tokens` | 100000 | the model's context window; wins over `context.maxTokens` |
| `--max-tokens` | 32000 | output limit of one response, not the window |
| `--temperature` | the provider's own | sampling temperature (0 to 2, decimal) of the model calls of this session; wins over the provider's `temperature` setting. An agent type with its own `temperature` keeps it. Not sent to `anthropic` and `openaiGpt62`, which reject it |
| `--context-strategy` | `compaction` | `compaction`, `mnemonic` or `scope`; wins over `context.strategy` |
| `--search-api-key` | `BRAVE_API_KEY` env var | Brave key for `web_search`; without it DuckDuckGo is scraped |
| `--thinking` | the provider's own | `minimal`, `low`, `medium` or `high`: default reasoning effort of the agent's requests for this session; wins over the provider's `thinking` setting |
| `--small-model` | off | bare, or `=false`; adds the small-model rules to the system prompt |
| `--resume` | `prompt` | `prompt` asks to continue the newest saved chat, `no` starts a new one, anything else is a chat id or prefix; `--prompt` and piped input never ask |
| `--plugin-dir` | `./plugins` if it exists | directory of plugin jars (see Plugins) |
| `--sandbox` | `local` | `local` (no isolation, for trusted single-user use only), `none` (as `local` without the path jail: the file tools and the shell reach any path; only with `--mode auto`, for a disposable container that is itself the sandbox) or `docker`: `bash` runs in a container with the project directory mounted ([SANDBOX](../docs/guides/sandbox.md)); wins over `sandbox.backend` |
| `--docker-image` | `python:3.12-slim` | image of the docker sandbox; wins over `sandbox.docker.image` |
| `--sandbox-scope` | `chat` | with `docker`: `chat` (one container per session, removed when the session ends) or `user` (one container for this user and project path, kept between runs and reused if running); fixed for the session; wins over `sandbox.docker.scope` |
| `--sandbox-profile` | `standard` | `standard` or `hardened` (no network by default, limits for temporary users) container profile; wins over `sandbox.docker.profile` |
| `--docker-remote` | off | bare, or `=false`; the docker daemon is on another machine: the project is uploaded to the container and backed up on exit and on `/sandbox backup` ([SANDBOX](../docs/guides/sandbox.md#remote-docker)); wins over `sandbox.docker.remote` |
| `--docker-remote-host` | from `DOCKER_HOST` | address where the remote host's published ports are reached |
| `--external-links` | `read` | `none`, `read` or `readwrite`: what the file tools do with a symlink or junction in the project whose target is outside it. `read` follows it for read tools and refuses writes through it, `readwrite` follows both (the approval prompt shows the resolved target), `none` refuses all; wins over `files.externalLinks`. The web app always uses `none` |
| `--sandbox-clean` | | no value; removes the sandbox container(s) of the startup directory, prints what was removed, exits. Project files stay |
| `--sandbox-clean-all` | | no value; removes every CLI sandbox container, then exits |
| `-h`, `--help` | | print usage |

Unknown arguments, or a flag without a value, stop the CLI with an error.

## Directories

On startup the CLI prints three directories:

| Directory | Location | Content |
|---|---|---|
| project dir | `--workdir` | the files the agent works on |
| scratch dir | `<project>/.jllm/scratchpad/<chatId>/<agentId>` | throwaway files, always writable |
| history dir | `<project>/.jllm/history/<chatId>/<agentId>/` | `messages.jsonl`, sub-agent runs, `mnemonic.json` |

When the project directory is not writable, scratch and history go under `sandbox.tempDir`
(default `${java.io.tmpdir}/agent-harness`). Chats persist there. At startup the CLI offers to continue the newest saved chat (`--resume prompt|no|<id>`, default `prompt`; `--prompt` and piped input never ask), see [USAGE](../docs/reference/usage.md#saved-chats-and-restarting).

The CLI has **no isolation**: shell commands run as the current user, and plan mode cannot stop a shell command from
writing to the project directory.

## Headless runs

`--prompt` runs one turn and exits; nobody is asked anything: every approval question (a tool call, the turn limit,
a stuck agent) is answered no. The exit code tells how the run ended (the `outcome` of `run_finished`):

| Exit code | Outcome |
|---|---|
| 0 | `completed` |
| 1 | `failed`, `refused`, or a failure before the run (provider, settings) |
| 2 | `stuck` |
| 3 | `max_turns`, `truncated`, `unverified` |
| 4 | `cancelled`, `--timeout` reached |
| 64 | usage error: unknown or invalid flags, `--sandbox none` without `--mode auto`, `--timeout`/`--json-result` without `--prompt` |

The interactive chat always exits with 0.

`--json-result FILE` is written when the run ends, and also when the CLI fails before or outside it (then `chatId`
is null and `outcome` is `failed`):

```json
{
  "chatId": "0199...",
  "outcome": "completed",
  "turns": 2,
  "durationMs": 1830,
  "usage": {"input": 2410, "output": 312, "cacheRead": 0, "cacheCreation": 0, "thinking": 120, "thinkingSource": "reported"},
  "costUsd": 0.0119,
  "toolCalls": [{"name": "write_file", "input": {"path": "out.txt", "content": "..."}, "isError": false}],
  "error": null
}
```

| Field | Meaning |
|---|---|
| `chatId` | the chat of the run (kept in the history dir) |
| `outcome` | as above; `cancelled` after `--timeout` |
| `turns` | model calls of the main agent |
| `durationMs` | wall time from the CLI start |
| `usage` | tokens of this run, sub-agents included (a resumed chat's earlier turns are not counted) |
| `usage.thinking` | the part of `usage.output` spent on thinking (reasoning); already counted in `output`, never add it |
| `usage.thinkingSource` | `reported` when the count comes from the provider (also when it is 0), `estimated` when the provider of any call reported none and it was estimated from the reasoning text (4 characters per token) |
| `costUsd` | estimate from the `pricing` of the providers that answered; 0 when unpriced |
| `toolCalls` | the main agent's calls in order (script calls included); `isError` true also for a call that got no result |
| `error` | the last error message, `timeout after N s`, or null |

In a container (a benchmark) run `--mode auto --sandbox none --prompt ...`: the container is the isolation, and the
task may need paths outside `--workdir` (such as `/tmp`). Never use `--sandbox none` on a machine with data to protect.

## Interactive session

The prompt shows the current mode (`edit> `). Each line is handled in this order:

1. an open numbered menu (`/tools`, `/mcp`, `/apis`, `/skills`, `/mode`) takes it as input;
2. a known slash command runs without calling the model;
3. anything else is a prompt and starts a run.

During a run the CLI prints:

| Output | Event |
|---|---|
| assistant text | `text` |
| `[tool] name {input}` | `tool_call` |
| `[result] ...` / `[result, error] ...` (cut at 300 chars) | `tool_result` |
| `[warning]`, `[error]` | `warning`, `error` |
| `[retrying: ...]` | `text_reset` |
| `[stuck] ...`, `[stop check failed, attempt N] ...` | `stuck`, `verify_failed` |
| `[retry] ...` | `retry` |
| `[login] ...` | `login_required`, `login` |
| `[compaction] {...}` | `compaction` |
| `[plan] ...` | `plan_ready` (suggests `/edit`) |
| `[cancelled]` | `cancelled` |
| `[queued steer]`, `[applied] ...` | `steer_queued`, `steer_applied` |
| `[instructions] sub/AGENTS.md` | `instructions_loaded` (a directory-scoped instruction file was added) |
| `[content warning] <file>: ...` | `content_warning` and the startup list: suspicious content in a loaded file (loaded anyway), one line per finding. Shown only, never stored |

Approvals show the tool and a preview, then `Allow? [y/N/a=allow for this chat]`: `y` allows once, `a` allows the tool
for the rest of the chat (sub-agents included), anything else rejects.

While a run is active, a line that is a known command (`/cancel`, `/followup <text>`, ...) runs it, and any other
line **steers** the agent: it is applied after the current tool calls (printed as `[queued steer]`, then
`[applied]`). `/followup <text>` is applied only when the agent would otherwise finish. `/cancel` clears both
queues. Ctrl+C cancels the run and exits; pressed three times in a row (or again while the
process is stopping) it kills the process at once. `/exit` or `/quit` leaves.

### Screen and keys

On a terminal the CLI is full-screen: results, the command line, a status line, and the list of running agents.
The arrows move between them:

| Where | Keys |
|---|---|
| results | Up/Down scroll a row, PgUp/PgDn a page, Home top, End latest. Down at the end goes to the command line |
| command line | type; Up goes to the results (inside a multi-line message it moves between its lines), Down goes to the agent list when agents run; Ctrl+P/Ctrl+N history; Tab completes `/commands`; Alt+Enter newline |
| agent list | Up/Down choose `main agent` or a running sub-agent, Enter opens its context: its own results, and what you type steers it. Esc returns to the main agent |

PgUp/PgDn scroll the results from anywhere. Shift+Tab cycles the permission mode, Ctrl+O expands the last tool call. On exit the
conversation is printed to the normal screen. Without a terminal (pipes, IDE consoles) the plain line mode is used.

## Slash commands

The commands are shared with every front end (`SlashCommands` in the harness; `/expand` is CLI only). `/help` lists them, plugin commands
included.

| Command | Effect |
|---|---|
| `/clear` | empty the conversation of this chat |
| `/new` | new chat in the same mode |
| `/compact [focus]` | summarize older context now (compaction strategy only) |
| `/mode` | numbered menu; `/mode <name>` sets it |
| `/default` `/plan` `/edit` `/auto` | set the mode |
| `/cancel` | cancel the current run |
| `/steer [@agent] <text>` `/followup <text>` | queue a message for the running agent (see above); `@agent` (e.g. `@explore#2`, or `@explore` when only one runs) steers that running sub-agent instead; a line typed during a run that starts with `@` is read the same way |
| `/providers` | lists the providers (configured and built-in) with the default, the active one (`*`), fallback order and whether you have a key |
| `/model` | menu: choose the model for new runs; `/model <provider>` sets it directly |
| `/undo [n]` | restore files changed by `write_file`/`edit_file` in the last n turns (shell changes only with `files.undoShellChanges`) |
| `/validation [off\|lenient\|strict]` | show or set the check of tool-call arguments for this chat |
| `/permissions` | list the permission rules from the settings (read-only) |
| `/tools` | menu: enable/disable tools and groups; `/tools enable\|disable <tool\|group>`; the `Google` tools (`google_search`, `google_url_context`, `google_code_execution`, Gemini provider only) are off until enabled here |
| `/mcp` | menu: MCP servers; `/mcp enable\|disable\|check <name>` |
| `/apis` | menu: REST APIs; `/apis enable\|disable\|check <name>` |
| `/skills` | menu: skills; `/skills enable\|disable <name>` |
| `/back` | one level up in a menu (also Esc or `b`) |
| `/cost` | tokens (input, output, cache read, cache write) and estimated cost; partial when turns were unpriced (`$1.23+ (2 turns unpriced)`) |
| `/price [provider [input output cacheRead cacheWrite reasoning \| clear]]` | USD per 1M tokens: no argument lists the providers' prices, a provider shows its price, numbers set and save it in `~/.jllm/settings.json` (`-` leaves one unset, `clear` removes them); `custom` changes the session entry only; a provider defined in the project or `--settings` file is changed there. The custom-provider chooser asks for the prices on a terminal (skippable) |
| `/settings export <file>` \| `/settings import <file>` | writes the sections of `~/.jllm/settings.json` to a JSON file, or puts each section of such a file into it (a section is replaced whole, the others stay) and reloads the providers; secrets are `env:NAME` references, never values |
| `/where` | working and scratch directory |
| `/sandbox clean|backup` | remove the sandbox container (project files stay) or copy the container workspace back |
| `/status` | context strategy, estimated context size against the window, usage, chat count, sandbox (runner, profile, scope, container, work dir, whether `run_js` uses the container storage) |
| `/chats` `/resume <id\|prefix>` `/title <text>` | list, switch, rename chats |
| `/chats delete <id>` `/chats clean [days]` | delete one chat; list chats older than `days` (default 30), `/chats clean confirm` deletes them |
| `/export [md\|html] [file]` | write the chat as a transcript into the scratch directory |
| `/login [name] [shared]` `/logout <name> [shared]` | OAuth login of providers, MCP servers and REST APIs with `oauth` (`api:<name>`, `mcp:<name>`); no name lists them with their state and the token store in use |
| `/expand [N]` | CLI only: show the full text of a cut tool result |
| `/exit` `/quit` | leave the CLI |

Menu toggles live in memory only; the settings file is the startup default.

## Local models

```sh
java -jar jllm-cli.jar --provider ollama --model qwen3:8b --context-tokens 32000
java -jar jllm-cli.jar --provider llamacpp --base-url http://localhost:8080/v1 --small-model
```

Ollama's OpenAI endpoint cannot set the context size per request. Raise it on the Ollama side
(`OLLAMA_CONTEXT_LENGTH` or `num_ctx` in a Modelfile) and keep `--context-tokens` below it. Model calls are serialized
by default (`execution.maxParallel`), which suits one local GPU. `--small-model` is described in the
[harness README](../libs/core/jllm-harness/README.md#embedding).

## Wiring

`Main` builds the harness with a `CwdLayout` (rooted at the project dir) and the runner chosen by `SandboxFactory`, `FileChatSessionStore`,
`FileHistorySubAgentRunLog` and `FileMnemonicStore`, then subscribes to the chat's events. Precedence for the same
setting: flag, then settings file, then default. See [USAGE](../docs/reference/usage.md) for the settings file and the event
contract.

### Credentials and user policy

The CLI is single-user, so it does not set the per-user hooks of the harness: no `credentialResolver`, no
`userPolicyResolver`, no `principalDirectory`. Chats are created with `sessions().create(null)`, so they have no
principal. What that means for each call:

- **Credentials:** the `Identity` of the harness resolves a caller with no principal, and the credential resolver is
  `CredentialResolver.NONE`. An MCP or REST call gets only the headers from the settings file (`headers` of the server
  or API), as before.
- **Tools and approval:** the user policy is `UserPolicy.ALL`, so every tool is offered and calls go through the
  harness approval policy (`ToolApprovalPolicy.byKind()` by default, and the permission mode).
- **Principal:** `sessions().principal(chatId)` returns `null`. Nothing in the CLI reads it.

The resolvers exist for embedders that serve several users from one process (see
[USAGE, Multi-user embedding](../docs/reference/usage.md#multi-user-embedding)). A CLI session could set them, but
`Main` does not, so the behavior above is fixed.

## Plugins

Plugin jars are loaded from `--plugin-dir DIR` (default `./plugins` if it exists; `mvn install` fills the repository
`target/plugins`). A plugin runs only when enabled under `plugins` in the settings file. `--plugins.ID.enabled=true|false` enables or
disables one for this run, and `--plugins.ID.settings.KEY=VALUE` sets a plugin setting; nothing writes the file. The
web application takes the same keys with the prefix, `--jllm.plugins.ID.enabled=true`.
