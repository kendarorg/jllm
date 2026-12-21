# jllm-dockerjs runner protocol, version 1

Wire contract between the server (the `jllm-dockerjs` engine, on the web node) and the runner launcher inside the sandbox
container. The server is the only authority: the runner only proposes tool calls. Both sides must implement exactly
this document; the image is pinned independently of the server, so the `v` field is checked on every message.

## 1. Transport

- One long-lived `docker exec -i -u jsrunner <container> /opt/jllm/jsrunner/jsrun` per script run (section 13). The `jsrun`
  launcher spawns the runner (separate OS user, own process group, resource limits) and relays; the sandbox-agent daemon
  is not involved.
- Server to runner: the exec process's **stdin**. Runner to server: its **stdout**. **stderr** is diagnostics only
  (free text, never parsed for decisions, capped at 16 KiB then dropped).
- Framing: JSON Lines. One JSON object per line, UTF-8, terminated by a single `\n`, no embedded raw newlines (JSON
  escapes them). A line is never split across messages. Blank lines are ignored.
- Arguments, results, code and console output travel only inside message bodies. Nothing is passed in argv or
  environment, except the run id and token (see 2).
- No TCP port, no socket file: the channel exists only through the exec tunnel.
- Closing stdin (server gone, exec killed) is an implicit `kill` (see 7).
- Encoding of numbers: `call` numbers and counters are JSON integers; durations are integer milliseconds.

## 2. Identity, token, version

Every message carries:

| field | type | meaning |
|---|---|---|
| `v` | integer | protocol version, `1` |
| `type` | string | `start`, `call`, `result`, `heartbeat`, `kill`, `done`, `error` |
| `run` | string | run id, unique per run, 8..64 chars `[A-Za-z0-9_-]` |
| `token` | string | per-run secret, 32 random bytes as 43 chars base64url, minted by the server per run |

- The server generates `run` and `token`, passes both as the first line (`start`) over stdin, and never reuses them.
  The token is never logged and never put in argv or env. The runner echoes it on every message; the server compares in
  constant time and treats any mismatch as a forged message (section 9).
- A run id and token are valid only for the exec process that received `start`. Several runs may share one container
  (per-user container); each run has its own exec process, run directory and run id, and nothing is shared between them.
- Version negotiation: the runner answers a `start` whose `v` it does not support with `error` code
  `unsupported_version` (carrying `supported: [1]`) and exits. The server never retries with another version
  automatically; an image/server skew fails closed. Unknown `type` or unknown required field: `error` code
  `protocol`. Unknown *extra* fields are ignored (forward compatibility inside one `v`).

## 3. Messages

### 3.1 `start` (server to runner), exactly once, first line

```json
{"v":1,"type":"start","run":"r-7f3a9c","token":"q8Zp0n2m5G1b0kTn3wHcX9gJd4uVwLr7YzA1sEoBfhU",
 "chat":"chat-42","code":"const r = tools.read_file({path:'a.txt'}); return r.length;",
 "limits":{"timeoutMs":30000,"wallMs":300000,"statementLimit":1000000,"heapBytes":268435456,
           "maxCalls":200,"consoleBytes":51200,"resultBytes":1048576,"messageBytes":4194304,
           "silenceMs":30000,"heartbeatMs":5000},
 "tools":[{"name":"read_file","description":"Reads a file ...","group":"Files","kind":"READ_ONLY",
           "schema":{"type":"object","properties":{"path":{"type":"string"}},"required":["path"]}}]}
```

- `code`: the function body, same semantics as the in-process engine (`return` gives the value).
- `tools`: the allow list with descriptions; exposed in the script as `tools.<name with '-' replaced by '_'>(args)`,
  synchronous, returning the parsed JSON when the result is JSON, else the string; a failed or refused call throws an
  `Error` with the server's message.
- `limits` are advisory for the runner (it enforces them locally to fail fast) and authoritative on the server.
  `timeoutMs` is script CPU/wall time excluding time spent waiting for tool results; `wallMs` is total time including
  tool calls.

### 3.2 `call` (runner to server)

```json
{"v":1,"type":"call","run":"r-7f3a9c","token":"q8Zp...","n":1,"tool":"read_file","args":{"path":"a.txt"}}
```

- `n`: call number, starts at 1, strictly sequential. `args` is a JSON object (never a string-encoded JSON).
- The runner blocks the script until `result` for `n` arrives. Calls are strictly sequential in v1 (`Promise.all`
  is serialized, never two calls in flight).
- Redelivery: while `result n` has not arrived, the runner re-sends the identical `call n` every `resendMs`
  (default 5000, never faster than `heartbeatMs`). See section 6.

### 3.3 `result` (server to runner), answers `call n`

```json
{"v":1,"type":"result","run":"r-7f3a9c","token":"q8Zp...","n":1,"ok":true,"value":"hello world\n"}
```

```json
{"v":1,"type":"result","run":"r-7f3a9c","token":"q8Zp...","n":2,"ok":false,
 "error":"Too many tool calls in one script (limit 200): return what you have","code":"budget"}
```

- `value` is the tool's output as a string (already capped to `messageBytes` by the server; if capped, `truncated:true`).
- `ok:false`: `error` is the message thrown as `Error` in the script. `code` is one of `refused` (policy/gate/user
  denied or not on the allow list), `budget` (call cap or wall cap), `failed` (the tool threw), `sequence`
  (out-of-order number).
- The script may catch the Error and continue. Refusals do not end the run by themselves.

### 3.4 `heartbeat` (both directions)

```json
{"v":1,"type":"heartbeat","run":"r-7f3a9c","token":"q8Zp...","seq":17,"state":"waiting_tool"}
```

- Server to runner every `heartbeatMs` (default 5000) for as long as the server is alive and the run is not finished,
  including while it waits for a human approval of a tool call. Runner to server at the same rate; `state` is the run
  state (section 5). `seq` is a per-sender counter, informational.
- Any server message (heartbeat, result, kill) resets the runner's silence timer (section 8).

### 3.5 `kill` (server to runner)

```json
{"v":1,"type":"kill","run":"r-7f3a9c","token":"q8Zp...","reason":"timeout","graceMs":0}
```

- `reason`: `timeout`, `wall`, `cancel` (user stop, with grace), `cancel_now` (no grace), `memory`, `shutdown`, `forged`.
- `graceMs > 0`: the runner stops the script cooperatively (interrupt, `finally` blocks may run) and sends `done`
  with `ok:false`; after `graceMs` it is killed anyway. `graceMs = 0`: immediate, no reply required.
- Kill is best effort in-band; the server does not rely on it (section 7).

### 3.6 `done` (runner to server), exactly once, last line

```json
{"v":1,"type":"done","run":"r-7f3a9c","token":"q8Zp...","ok":true,"value":"11","console":"x\n",
 "consoleTruncated":false,"calls":1,"cpuMs":12,"wallMs":48}
```

```json
{"v":1,"type":"done","run":"r-7f3a9c","token":"q8Zp...","ok":false,"error":"Timeout: the script ran longer than 30 seconds",
 "code":"timeout","console":"","consoleTruncated":false,"calls":3,"cpuMs":30010,"wallMs":30500}
```

- `value`: `JSON.stringify` of the returned value, or absent when `undefined`. Capped to `resultBytes`; if exceeded the
  runner sends `ok:false`, `code:"result_too_large"`.
- `code` on failure: `script` (uncaught exception), `timeout`, `wall`, `statements`, `memory`, `stack`, `ast`,
  `console_flood`, `cancelled`, `result_too_large`, `internal`.
- Everything in `done` is attacker-controlled data: the server caps, sanitizes and taints it like any tool output, and
  ignores `calls`, `cpuMs`, `wallMs` for decisions (it keeps its own counters and clocks).

### 3.7 `error` (either direction), protocol level, not a script outcome

```json
{"v":1,"type":"error","run":"r-7f3a9c","token":"q8Zp...","code":"unsupported_version","message":"runner speaks 1","supported":[1]}
```

- Codes: `unsupported_version`, `protocol` (malformed or unknown message), `too_large` (message above `messageBytes`),
  `bad_token`, `unknown_run`, `busy` (launcher at its concurrent-run cap), `internal`, `silence`.
- After sending or receiving `error` the run is over: the runner kills the script and exits; the server treats the run as
  failed (fail closed, no in-process fallback) and kills the process group through `jskill`.

## 4. Size caps

All caps are per message line unless stated; a line over the cap is not parsed: the receiver answers `error`
`too_large` and the run ends.

| item | cap (default) | enforced by |
|---|---|---|
| any message line | `messageBytes` = 4 MiB | both |
| `start.code` | 256 KiB | server before sending |
| `call.args` | 1 MiB | server (ends the run: failed, kill reason `forged`, error "The script runner sent a call with arguments above 1024 KB"; no `result` is sent, answering would desync call numbering) |
| `result.value` | 1 MiB, then truncated with `truncated:true` | server |
| `done.value` | `resultBytes` = 1 MiB | runner, then server |
| console output | `consoleBytes` = 50 KiB total per run, extra dropped, `consoleTruncated:true` | runner and launcher |
| stderr | 16 KiB | launcher |
| `maxCalls` | 200 | server (authoritative), runner (fast fail) |

Launcher and runner buffer at most `messageBytes + 1` bytes per line and `consoleBytes` of console; a script cannot grow
either buffer beyond these. The server reads lines with a bounded reader (never an unbounded `readLine`).

## 5. Run states

```
created --start--> starting --first message from runner--> running
running --call--> waiting_tool --result--> running
running|waiting_tool --done--> finished
any non-final --kill / silence / error / exec exit--> killed
```

| state | meaning |
|---|---|
| `created` | server minted run id and token, exec not yet started |
| `starting` | `start` sent, no runner message yet (bounded by `startMs`, default 10000, else `killed`, code `start_timeout`) |
| `running` | script executing; script clock runs |
| `waiting_tool` | a `call n` is pending; script clock is paused (same rule as the in-process engine), wall clock runs |
| `finished` | `done` received and accepted; terminal |
| `killed` | terminated by timeout, cancel, silence, error, forged message or process exit without `done`; terminal |

A message that is invalid in the current state (for example `call` while `waiting_tool` with a different `n`, or any
message after `finished`) is a protocol violation: handled as a forged call (section 9) and ends the run.

## 6. Idempotency and redelivery

- `n` is the idempotency key. The server keeps, per run, `lastN` and the cached `result` of `lastN`.
- `call n` with `n == lastN + 1`: authorize, execute through the normal pipeline, cache the result, send `result n`,
  `lastN = n`.
- `call n` with `n == lastN` (redelivery, lost `result`): the cached `result n` is sent again, **the tool is not
  executed again**, and the call does not count against the budget. This is what prevents a double write.
- `call n` with any other `n` (gap or older): refused as `sequence`, counted as a forged call.
- A redelivered `call n` whose `tool` or `args` differ from the first delivery is a forged call: the cached result is
  not returned, the run is killed.
- The runner re-sends `call n` until `result n`, ignores `result` with `n` different from the pending one, and ignores a
  duplicate `result n` after the first.
- If the server crashes after executing but before sending, the run dies with it (no resume across node failover in v1).

## 7. Lifecycle, kill, process ownership

- The server owns all clocks: script time (paused while `waiting_tool`), wall time, `startMs`. On expiry it sends
  `kill` and, without waiting for the reply when `graceMs = 0`, asks the in-container `jskill` (separate `docker exec`, section 13) to kill the
  runner's process group for that run id. If `jskill` does not finish within `daemonKillMs` (default 3000) it kills or
  restarts the container through Docker. A killed run reports `ok:false` with the matching message
  (`Timeout...`, `Cancelled by the user`, ...), never an in-process rerun.
- User stop: `kill` reason `cancel` with `graceMs` = the configured grace period, then the forced kill.
- Closing the exec's stdin, or the exec process exiting, ends the run (`killed`). EOF on stdin is read by the runner as
  `kill` reason `shutdown`.
- On any end the launcher removes the run's temp directory and processes; the run id is not reusable.

## 8. Silence timeout (dead-man's switch)

- `silenceMs` (default 30000, in `start.limits`): the runner exits by itself, killing the script, if it received no
  server message of any kind (heartbeat, result, kill) for `silenceMs`. It then writes `error` `silence` (best effort).
- Heartbeats count, so a run waiting for a human approval much longer than `silenceMs` survives while the server is
  alive, and dies within `silenceMs` after the server disappears.
- The server applies the same rule in reverse: no runner message (any type, including `heartbeat`) for
  `silenceMs * 2` ends the run as `killed`, code `runner_silent`. A runner that is inside a long script keeps sending
  heartbeats; a hung runner stops doing so.
- Constraint: `heartbeatMs * 3 <= silenceMs`.

## 9. The runner is untrusted (server obligations)

The server accepts a `call` only if all hold, otherwise it answers `result` `ok:false` (and, for 4 to 6, kills the run)
and records an audit event `forged` distinct from normal refusals:

1. `run` is the active run of this exec process and `token` matches (constant time).
2. State is `running` and `n` follows section 6.
3. `tool` is on the run's allow list (the same list the in-process engine exposes; never shell, sub-agents, nested
   scripts) and `args` is a JSON object within caps.
4. `calls <= maxCalls` and wall time not exceeded.
5. Every call goes through the same gating as a call from the in-process engine (permission rules, approvals, taint,
   hooks). A forged call can do nothing the real script could not.
6. The message parses within `messageBytes`.

`done.value`, `done.console` and `error.message` are attacker-controlled: capped, sanitized and tainted by the server
like any tool output. Any `done` for a run already `killed` is dropped.

## 10. Limits the runner applies to itself

Because the runner shares the container's cgroup with the agent's commands, the launcher starts it with its own limits:
heap cap (`heapBytes`), address-space limit, `pids` limit, CPU time (`timeoutMs` plus margin), no network, a separate
OS user from the agent's commands, own process group. The statement cap and call-depth/AST limits mirror the
in-process engine (`statementLimit`, `maxStackFrames`, `maxAstDepth` in settings). Defaults for all of the above come
from `jllm-js` settings and travel in `start.limits`.

## 11. Audit events (server side)

One event per `call`, fields: run id, call number, tool, decision. Decisions: `allowed`, `replayed` (redelivery served
from cache), `refused` (policy/gate), `budget`, `failed` (tool threw), `forged` (sections 6 and 9, alertable). Tokens
and argument bodies are never logged.

## 12. Example session

```
S->R {"v":1,"type":"start","run":"r-1","token":"T","chat":"c1","code":"return tools.write_file({path:'o.txt',content:'x'});","limits":{...},"tools":[...]}
R->S {"v":1,"type":"heartbeat","run":"r-1","token":"T","seq":1,"state":"running"}
R->S {"v":1,"type":"call","run":"r-1","token":"T","n":1,"tool":"write_file","args":{"path":"o.txt","content":"x"}}
S->R {"v":1,"type":"heartbeat","run":"r-1","token":"T","seq":1,"state":"waiting_tool"}   (approval pending, 2 minutes)
R->S {"v":1,"type":"call","run":"r-1","token":"T","n":1,"tool":"write_file","args":{"path":"o.txt","content":"x"}}   (redelivery)
S->R {"v":1,"type":"result","run":"r-1","token":"T","n":1,"ok":true,"value":"wrote 1 bytes"}   (executed once)
S->R {"v":1,"type":"result","run":"r-1","token":"T","n":1,"ok":true,"value":"wrote 1 bytes"}   (resent from cache, ignored by runner)
R->S {"v":1,"type":"done","run":"r-1","token":"T","ok":true,"value":"\"wrote 1 bytes\"","console":"","consoleTruncated":false,"calls":1,"cpuMs":4,"wallMs":120000}
```

## 13. Launch

Fixed interface between the engine and the image (`docker/sandbox`). Both commands run inside the sandbox container,
which the server has already started (the container is created with a read-only root, `/tmp` tmpfs, no capabilities and
the agent user 1000:1000; the runner has a different user).

- **Start a run**: `docker exec -i -u jsrunner <container> /opt/jllm/jsrunner/jsrun`. JSON Lines over stdin/stdout as in
  sections 1 to 12; stderr is diagnostics only (at most 16 KiB). The first stdin line is `start`. Nothing is passed in
  argv or env. `-u jsrunner` is mandatory: it is the OS user that owns the runner, the run directories and the kill
  right, and it is not the agent's user.
- **Kill a run**: `docker exec -u jsrunner <container> /opt/jllm/jsrunner/jskill <runId>`: kills the run's process group
  (SIGKILL). The same `-u jsrunner` is required, because the agent's user cannot signal the runner. Exit codes: 0 killed
  or already gone, 2 bad run id, 3 unknown run (no such run directory, for example a run that never started or already
  ended), 4 failed. The server issues it when a `kill` with `graceMs = 0` is sent, after the grace period of a `cancel`,
  and on any server-side end of a run; it is idempotent.
- **`jsrun` behaviour** (the launcher is a relay with a hard boundary around the runner, the runner is the
  `/opt/jllm/jsrunner/runner` native binary):
  - Reads the first line (at most 4 MiB), answers an `error` and exits with 2, without starting a runner, for: `v`
    not 1 (`unsupported_version`, `supported:[1]`), a malformed `start` or run id or token (`protocol`), a run id whose
    directory already exists (`protocol`, ids are never reused), more than `JSRUN_MAX_RUNS` (default 8) live runs in the
    container (`busy`), no private run directory or no runner (`internal`).
  - Creates the run directory `<tmp>/jllm-js/<runId>` (mode 0700, owned by `jsrunner`; the base directory must be private
    to that user or the launch fails closed); it is the runner's cwd, `HOME` and `TMPDIR`, and holds the file `pgid`
    that `jskill` reads. It is removed when the run ends, before the launcher exits; after `done` the server waits for
    the end of the launcher's output (at most 6 s) before it reports the result, so a finished run leaves no directory.
  - Starts the runner in a new session (its pid is the process group id) with a minimal environment (`HOME`, `TMPDIR`,
    `LANG` only) and `-Xmx<heapBytes>`, and rlimits: address space `2 x heapBytes + 1 GiB`, processes `256` (per OS
    user), CPU time `ceil(timeoutMs / 1000) + 10 s` (hard limit 2 s later), file size 1 MiB, open files 64, core 0.
    `start.limits` values are clamped to hard ceilings in the launcher (heap 2 GiB, timeout 1 h, messageBytes 64 MiB).
  - Relays every server line to the runner and every runner line to the server, with bounded line reads
    (`messageBytes`): a longer line ends the run with `error` `too_large`. Runner lines for another `run` or that are
    not JSON are dropped; nothing is relayed after `done`. In `done`, `console` is cut to `consoleBytes` (setting
    `consoleTruncated`) and a `value` above `resultBytes` becomes `ok:false`, `code:"result_too_large"`.
  - Dead-man timer: no server line for `silenceMs` plus 2 s kills the run group and writes `error` `silence`; every server
    line (heartbeat, result, kill) resets it; stdin EOF kills the run group after 1 s. A `kill` with `graceMs = 0`
    kills the group at once, with `graceMs > 0` after `graceMs` plus 1 s if the runner has not left. The runner must leave
    within 2 s of its `done`.
  - A runner that exits without `done` is reported as `error` `internal` (`the runner ended with code N`/`signal N`);
    the launcher exits 0 after a relayed `done`, 1 otherwise, 2 for the refusals above.
  - Concurrent runs are independent processes (own directory, session, limits); the OS-user process limit is shared.
