# Tools

What the model can call, how tools are grouped, selected per chat and gated. To write your own tool see
[EXTENDING §1](extending.md#1-tools).

## 1. Built-in tools

| Tool | Group | Kind | Input | Notes |
|---|---|---|---|---|
| `read_file` | Files | READ_ONLY | `path`, `offset?`, `limit?` | numbered lines, at most 2000 lines / 50 KB per call, then `[showing lines 1-2000 of N; continue with offset=2001]`; text files over 1 MB are refused; pdf and docx are read through [document readers](#document-readers) |
| `write_file` | Files | FILE_EDIT | `path`, `content`, `append?` | creates parent dirs; `append: true` adds to the end (for large files written in parts); preview is a `-`/`+` diff |
| `edit_file` | Files | FILE_EDIT | `path`, `old_string`, `new_string`, `replace_all?`, or `edits[]` | `old_string` must be unique unless `replace_all`; tolerates trailing whitespace and smart quotes/dashes (only if the match is unique); keeps BOM and CRLF; `edits` applies several replacements against the original text, all or none; the result is a short diff; a miss lists the closest lines |
| `glob` | Files | READ_ONLY | `pattern` | at most 200 paths, sorted; `**/x` also matches top-level files |
| `ls` | Files | READ_ONLY | `path?` | one directory, not recursive: directories first (`d name/`), then files (`f name size`); at most 200 entries; not available on a remote (docker daemon) work dir |
| `grep` | Files | READ_ONLY | `pattern` (Java regex), `path?`, `glob?` | `path:line:text`, at most 200 hits, files over 1 MB skipped |
| `grep_code` | Files | READ_ONLY | `path?`, `glob?`, `pattern?` | definition lines (block openers, or `pattern`, a Java regex) per file |
| `bash` | Shell | OTHER | `command`, `timeout_seconds?` | runs through the `SandboxExecutor`; timeout capped at 600 s; stderr is merged into stdout; only the last 50 KB are kept and the result says `[output truncated: N lines omitted; log: <scratch>/bash-N.log]` (read the log with `read_file` or `grep`); the log itself is capped at `sandbox.outputLogMaxBytes` (default 50 KB, 0 = unlimited) and the result then says `log (itself truncated):` |
| `web_search` | Web | READ_ONLY | `query`, `count?` (≤ 20) | Brave with a key, DuckDuckGo HTML otherwise |
| `wikipedia_search` | Web | READ_ONLY | `query`, `lang?`, `count?` | titles, URLs, snippets |
| `web_fetch` | Web | READ_ONLY | `url` | http/https only; HTML reduced to text; cut at `fetchMaxChars` (40000); asks once per host (see [per-host approval](#per-host-web-approval)) |
| `web_download` | Web | READ_ONLY | `url`, `path` | writes the bytes unchanged to `path` in the chat work dir, returns path, size and content type; refused above `web.downloadMaxBytes` (100 MB, no file left); counts against `storage.maxBytes`; asks per host like `web_fetch` |
| `web_allowed` | Web | READ_ONLY | `address` | `ALLOWED` or `NOT_ALLOWED` (second line: the reason) for the host of a URL, host name or IP under `web.blockLocalHost` / `web.blockExtraAddresses`; protocol, port, path and parameters are ignored; names are resolved; an unresolvable name is `NOT_ALLOWED` while a block is active; never asks for host approval; advisory only, `web_fetch` and `web_download` still enforce the guard on every hop |
| `run_js` | Js | OTHER | `code`, `timeoutSeconds?` | only with the `jllm-js` plugin, see [JS](js.md) |
| `skill` | Skills | READ_ONLY | `name` | only when skills are configured ([SKILLS](skills.md)) |
| `task` | Agents | READ_ONLY | `prompts[≤8]`, `subagent_type?` | sub-agent fan-out; main agent only |
| `request_tool_group` | Agents | READ_ONLY | `groups[]` | only while groups are missing; main agent only |
| `history_recall` | Memory | READ_ONLY | `id?`, `query?`, `file?`, `scope?`, `offset?` | `id` + `query` searches inside that text (matching lines with offsets); mnemonic strategy only ([CACHES §4](../reference/caches.md#4-mnemonic-strategy)) |
| `todo_write` | Todo | READ_ONLY | `todos[]` (`id?`, `content`, `status`) | every strategy unless `context.todos: false` (always with scope): replaces the whole list, at most one `in_progress`; emits the `todos` event ([CACHES §5](../reference/caches.md#5-scope-strategy)) |
| `todo_read` | Todo | READ_ONLY | none | like `todo_write`: the current list |
| `mcp__<server>__<tool>` | `Mcp/<server>` | READ_ONLY if `readOnly`, else OTHER | server schema | [MCP](mcp.md) |
| `<api>__<operationId>` | `Rest/<api>` | READ_ONLY for GET/HEAD, else OTHER | built from the spec | [MCP §3](mcp.md#3-rest-apis-openapi) |

`builder.withoutStandardTools()` drops Files, Shell and Web; `builder.withoutTools(names)` drops only the named standard tools (absent, not hidden), and a plugin can call `registrar.replaces(name)` to do the same and keep the tool from coming back through `HarnessToolRegistry.setSource`. `task`, `request_tool_group`, `history_recall` and the
todo tools are not in the registry: the loop adds them to the tool list of each request.

### Tool kinds

| Kind | Meaning | Effect |
|---|---|---|
| `READ_ONLY` | changes nothing | never asks; offered to read-only sub-agents |
| `FILE_EDIT` | writes files in the jail | runs unasked in `edit` and `plan` (confined to scratch in `plan`) |
| `OTHER` | anything else (shell, network writes) | asks except in `auto` |

## 2. Path jail

All file tools resolve paths against the chat's working directory and reject anything that escapes it, including
through symlinks (the deepest existing ancestor is resolved with `toRealPath`).

The check is not the only protection: `PathJail` (in `jllm-fs`) does every read, write, directory creation, listing and
delete itself, walking the path again from the real root, one component at a time, without following links. A link
whose target is inside the working directory is always followed (at most 40 hops); a dangling one is refused; one that
leaves it follows `files.externalLinks` (below). An atomic write puts its temporary file next to the target through the jail too, so a directory swapped for a
link between the check and the open cannot redirect the write. On Linux and macOS the walk uses `openat` with
`O_NOFOLLOW` on directory handles and is race-free. On Windows (and any file system without secure directory streams)
the final component is opened without following links and without sharing delete, and the real path is checked again
after the open; **a process on the host that swaps a directory for a junction and back inside that window can still win
the race** (accepted: creating a junction needs a host shell, which has no jail anyway). A hard link in the work dir to
a file of another user is not rewritten in place (Linux, macOS; Windows does not expose the link count). `ls` lists
links as links; `glob`, `grep` and `grep_code` visit a link to a file inside and never enter a link to a directory
inside (its files are listed where they lie).

### Links that leave the work dir (`files.externalLinks`)

A symlink or junction inside the work dir whose target is **outside** it is decided by the setting `files.externalLinks`
(CLI flag `--external-links`):

| Value | Reads (`read_file`, `ls`, `glob`, `grep`, `grep_code`, document readers) | Writes (`write_file`, `edit_file`, atomic writer, `web_download` target, checkpoint undo) |
|---|---|---|
| `none` | refused: `<path> is a link that leaves the work dir` | refused, same message |
| `read` (default) | followed; `glob`, `grep` and `grep_code` enter a linked directory (once, never a link to an ancestor of the work dir) | refused; the message names `files.externalLinks`; undo reports the file as `not restored` and keeps its checkpoint |
| `readwrite` | followed | followed; the approval prompt of `write_file` and `edit_file` shows `link -> resolved target`, not only the link path |

Chains work as one: every hop is judged by where it lands, so a link inside that points to another link that leaves the
dir follows the mode of the last hop. A recursive delete (checkpoint cleanup, the daemon's `DELETE /file`) removes a
link and never enters it. A path that leaves the work dir without any link (`..`, an absolute path) is refused in every
mode. A script run by `run_js` in a shared work dir is confined to its scratch dir and always uses `none`.

**The web app never follows an outside link**, reads or writes: it forces `none` when it builds the harness and
ignores the key; when the settings carry it with another value, one `WARN` is logged at startup. There is no per-user
or UI setting. In docker daemon mode the container daemon receives the mode (`JLLM_EXTERNAL_LINKS`) when the container
is created ([SANDBOX](sandbox.md)). The shell is not covered by any of this: `bash` runs as the host user and follows
every link.

```mermaid
flowchart TD
    P["path from the model"] --> A{"absolute and under<br/>the scratch dir?"}
    A -->|yes| S["resolve in scratch"]
    A -->|no| W["resolve in working dir"]
    W --> E{"normalized path or its real<br/>ancestor outside the root?"}
    S --> E
    E -->|yes| X["error: Path escapes the work dir"]
    E -->|no| OK["use it"]
    OK --> PL{"write in plan mode?"}
    PL -->|"relative path"| SC["redirected to the scratch dir"]
    PL -->|"absolute, outside scratch"| X2["error: working directory is read-only"]
    PL -->|no| DONE["read / write"]
```

`glob` and `grep` walk the working directory. In plan mode `bash` runs with the scratch directory as its current
directory; the local runner cannot enforce it (plan mode is advisory for `bash` there), and the container runner's `bash` is a convention too; the file tools refuse writes outside the scratch directory in both.

## 3. Registry and ordering

`HarnessToolRegistry` holds the core tools (standard + injected + `skill`) and one list per external source (each MCP
server, each REST API). Every change publishes a new immutable snapshot sorted by `(group, name)`.

- The order does not depend on the injection order, so the tool block of the request is byte-stable (prompt cache,
  see [CACHES §1](../reference/caches.md#1-prompt-cache-layout)).
- Duplicate names are rejected at `build()`, and when a source is enabled later (nothing changes then).
- Names must match `[a-zA-Z0-9_-]{1,64}`; MCP and REST names are sanitized and cut to 64 characters.
- `/tools disable <name|group>` hides tools from the next request; the snapshot is kept.
- A tool with `enabledByDefault() == false` (the `Google` group, see [Google Gemini](../reference/usage.md#google-gemini-native-client))
  is listed but **off until a person turns it on**: `/tools enable <name>` in the CLI (the whole run), or in a web chat's own tool
  set (`ChatToolSet`: in the set, switched off at capture; a set captured before the tool existed never offers it).
  `ChatSessionService.chatAllowsTool` enforces it when the tools are offered and at dispatch; the group selector
  always keeps its group so the choice is not lost to the shortlist.

## 4. Tool set of a chat

The tool list of a chat is decided once, on its first message, and stored in the session (`toolGroups`). It only grows.

```mermaid
sequenceDiagram
    participant L as AgentLoop
    participant S as ChatSessionService
    participant TS as ToolSelector
    participant F as fast or main model
    L->>S: hasToolGroups(chat)?
    alt first message
        L->>TS: selectGroups(userText, registry.all())
        alt more than toolBatchThreshold (12) tools
            TS->>F: simpleComplete(tool-selector-system, request + catalogue, 256 tokens)
            F-->>TS: ["Web", "Mcp/docs"]
            TS-->>L: chosen + coreGroups (Files, Shell)
        else few tools, or bad answer
            TS-->>L: null = every tool
        end
        L->>S: setToolGroups (persisted)
    end
    L->>L: tools = forGroups(groups) + strategy tools + request_tool_group (if groups missing) + task
    Note over L: re-read every turn
    opt model calls request_tool_group
        L->>S: addToolGroups, visible from the next model call
    end
```

Sub-agents choose their own set with the same selector, from the registry filtered by their type (`tools` list,
`readOnly`). They never get `task` or `request_tool_group`.

## 5. One tool call

All `tool_use` blocks of a response run concurrently on virtual threads; results are appended in the original order
and every `tool_use` always gets a `tool_result`.

```mermaid
flowchart TD
    U["tool_use"] --> K{"in this turn's tool list?"}
    K -->|no| R1["error: Unknown tool"]
    K -->|yes| VAL["validate arguments (off / lenient / strict)"]
    VAL -->|invalid| R0["error: Invalid arguments"]
    VAL -->|valid| PRE["PRE_TOOL hooks<br/>deny / rewrite input / add context"]
    PRE --> G["PermissionGate: ALLOW or ASK"]
    G --> AU{"AUTO + classifier + not READ_ONLY?"}
    AU -->|yes| CL["ToolClassifier"] -->|not SAFE| ASK["ASK"]
    AU -->|no| GR
    CL -->|SAFE| GR
    ASK --> GR{"ASK and chat grant?"}
    GR -->|yes| ALLOW["ALLOW"]
    GR -->|no| HD
    ALLOW --> HD{"hook denied?"}
    HD -->|yes| R2["error: Denied by a hook"]
    HD -->|no, DENY| R3["error: Denied by permission policy"]
    HD -->|no, ASK| AP["approval_request, wait (600 s)"]
    AP -->|rejected| R4["error: user rejected"]
    AP -->|approved| RUN
    HD -->|no, ALLOW| RUN["execute; cut at toolMaxChars"]
    RUN --> POST["POST_TOOL hooks: add context"]
```

The arguments are checked first, before hooks, permissions and approval, so the user is never asked about a malformed
call. An invalid call returns `Invalid arguments for '<tool>': <problems>. Expected input schema: <schema>` and the
model corrects it on its next turn. Modes (`output.validation` in the settings, default `lenient`; `/validation
[off|lenient|strict]` overrides it for the chat):

| Mode | Behaviour |
|---|---|
| `off` | no check |
| `lenient` | repairs `"5"` for an integer or number, `"true"` for a boolean, and `null` for an optional field; rejects the rest |
| `strict` | the input must match the schema exactly |

The default check is JSON Schema (draft 7) on `inputSchema()`; a schema the library cannot compile is skipped with a
warning. Replace it with `new AgentHarnessBuilder().toolInputValidator(v)`, or add a further check after it with
`addToolInputValidator(v)`. A `ToolInputValidator` returns the input to use and the list of problems; chained
validators see the input as repaired by the previous one.

An exception from `execute` becomes an error result (`Error: …`); the loop goes on. A sub-agent's approval
requests go to the user through the parent's event sink, titled `[<type> #n] <tool>`; dialogs of one chat are shown
one at a time. `PermissionGate` returns only `ALLOW` or `ASK`; `DENY` is what an `ASK` becomes in a loop run
with `interactive=false` (the built-in main and sub-agent loops are both interactive).

The permission step of the flowchart is one pure function, `ToolExecutor.decide(AuthorizeInput)` returning an
`AuthorizeOutcome` (decision, taint warning, approval unavailable): free tool, read-only, admin rule, mode, gate answer,
grants, taint and classifier verdict in; no side effects. `ToolExecutorAuthorizeTest` checks it against a copy of the
previous logic over the whole input space. Taint (untrusted output in the chat) survives compaction: when a tool
result is cleared (`ClearedResult.TEXT`), `TaintTracker.prune` keeps its taint until the next user message.

## 6. Output limits

| Limit | Default | Where |
|---|---|---|
| `output.toolMaxChars` | 30000 | text of a tool result kept in the context |
| `output.eventMaxChars` | 2000 | text in the `tool_result` event |
| `web.fetchMaxChars` | 40000 | `web_fetch` body before the context limit |
| `web.downloadMaxBytes` | 100000000 | largest file `web_download` accepts |
| `web.fetchMaxBytes` (settings) | 5242880 (5 MB) | largest response body `web_fetch` reads; `<= 0` = default |
| `web.blockLocalHost` (settings) | `false` | `true`: `web_fetch` and `web_download` refuse loopback, link-local (169.254.169.254), private, any-local, shared `100.64.0.0/10`, benchmark, reserved, multicast, broadcast, IPv6 `fc00::/7` and `fec0::/10`, and IPv6 forms carrying one of these IPv4 addresses (mapped, NAT64, 6to4, Teredo), on the first URL and on every redirect, before the host-approval question. The shipped web release sets it `true` |
| `web.blockExtraAddresses` (settings) | `[]` | more entries to refuse: IP, CIDR (`10.0.0.0/8`), host name or `*.suffix`; works without `blockLocalHost`. With any block active an unresolvable name is refused, and the connection goes to the addresses that were checked (pinned through a JVM name resolver), so DNS rebinding is not followed |
| `files.maxReadBytes` (settings) | 1000000 | the most text one `read_file` returns and the largest file `edit_file` changes (`grep` skips larger files); `<= 0` = default |
| `sandbox.outputLogMaxBytes` (settings) | 51200 | cap of the spill log of a long `bash` output; `0` = unlimited |
| `storage.maxBytes` | -1 (no limit) | total size of a chat storage (web: the work dir of the chat; CLI: `<project>/.jllm/scratchpad/<chatId>/`). A write by `write_file`, `edit_file` or `web_download` that would exceed it fails and creates no file. Project files edited by the model in the CLI are outside the chat storage and are not counted; writes made by a shell command are not counted until the next start |
| REST response | 20000 | `RestApiToolProvider` |
| `history_recall` page | 12000 (`mnemonic.recallMaxChars`) | per call, continue with `offset`; the first page of a longer text says how much is left and to search it with `{"id", "query"}` |
| `context.scope.offloadChars` | 20000 | `scope` strategy: a larger result is offloaded to a file, head and tail stay (applies after the `toolMaxChars` cut) |

## Document readers

`read_file` looks up the file extension in the registered `DocumentReader`s (`extensions()`, `extract(InputStream, String fileName)`; the stream is opened through the path jail), extracts
the text and then applies `offset`, `limit` and the line cap to it. The path jail runs before the reader. A binary
extension with no reader answers `No reader for .pdf; add the jllm-pdf module` (`jllm-docs` for docx). Extraction has a 30 s timeout and a
5 MB text cap; the binary file may be up to 50 MB.

| Module | Extensions | Notes |
|---|---|---|
| `jllm-pdf` | `pdf` | Apache PDFBox 3; text only, `--- page N ---` markers; scanned PDFs answer "no extractable text (scanned?)"; password-protected files fail with a clear error |
| `jllm-docs` | `docx` (and `doc`) | JDK ZIP + StAX, no dependency; headings as `#`, list items as `-`, table rows as `a \| b`; headers, footers and comments skipped; tracked insertions kept, deletions dropped; legacy `.doc` answers "legacy .doc not supported, convert to docx" |

The front ends carry neither: `mvn install` copies each plugin jar to `target/plugins/`; pass that directory with
`--plugin-dir` (CLI) or `jllm.plugin-dir` (web), default `./plugins`, and enable the plugin: `"plugins": {"pdf":
{"enabled": true}}` in the settings file, `--plugins.pdf.enabled=true` for one CLI run, or
`--jllm.plugins.pdf.enabled=true` in the web application. An embedder can add the module as a dependency and call
`builder.plugin(new PdfPlugin())` (no settings entry needed), or `builder.discoverPlugins()` plus `plugins` settings.
Own formats: `builder.documentReader(reader)` or `registrar.documentReader(reader)`.

## Checkpoints

The first time a user turn writes a file with `write_file` or `edit_file`, the old content is copied to
`<workdir>/.jllm/checkpoints/<chatId>/<turn>/` (files that did not exist are recorded and deleted on undo).
`/undo [n]` restores the last n turns that edited files. Files changed by `bash` are not recorded and not restored,
unless `files.undoShellChanges` is on (a scan of the work dir around each shell command; limits and exclusions in
[USAGE](../reference/usage.md#undo-of-shell-changes)).

## Per-host web approval

`web_fetch` and `web_download` ask before contacting a host, although they are `READ_ONLY`; `web_search` and
`wikipedia_search` call fixed hosts and never ask. The question is an `approval_request` event with `type: "host"`,
the `host`, and the full URL as `preview`. The user answers once, or grants "this host and its subdomains for this
chat".

- A grant for `example.com` covers `example.com` and `*.example.com` on a label boundary (`badexample.com` is not
  covered); a grant for `www.example.com` does not cover `example.com`.
- Matching is on the host as written in the URL: lowercase, trailing dot removed, IDN converted to ASCII, port and
  scheme ignored. An IP literal matches only itself; there is no DNS resolution, so a name grant does not cover the
  IPs it resolves to and the reverse.
- Redirects are followed by the tool (at most 5 hops, https to http refused). A redirect to a host not granted asks
  for that host; a denial fails the call with an error naming the target.
- Grants are per chat and are kept with the other chat grants. They still hold after the chat has read untrusted
  output, unlike tool grants: a host not granted always asks, and that is what stops data leaving.
- `deny` permission rules on the tools apply first. A run that cannot ask (non-interactive) refuses a host not
  granted, in every permission mode.
- `ToolContext.hosts()` is the approver; `null` (direct calls in tests or embedding code) allows every host.

### Invalid certificates

When the TLS certificate of a host is not valid (self-signed, expired, wrong name, unknown authority), `web_fetch`
and `web_download` do not fail at once: they ask, with an `approval_request` of `type: "insecure_cert"` that shows the
reason, and the call goes on without checking the certificate only if the user says yes.

- The answer covers that one call and that one host, never the chat: the next call asks again. A redirect to another
  host with a bad certificate asks again for that host.
- A refusal, a run that cannot ask, or a context without a `HostApprover` fail the call with an error naming the host
  and the reason.
- The question comes after the per-host question above, which still applies. Network errors and timeouts are not
  certificate problems and fail as before.
