# Long-running flows: code-owned todos, status snapshots, bounded loops

## Goal

Let a flow drive a long task unattended without the model holding the state:

- loops gated by code, with hard bounds and stall detection;
- a todo list owned by the run, which only code can close;
- a status snapshot written at every iteration, append-only and searchable, saved as files in the run's scratchpad;
- task prompts built from the latest status and the current todo, not from the chat history;
- commands run in the sandbox, with full logs kept on disk.

## Current state (main, 44b5a72)

| Need | What exists | Gap |
|---|---|---|
| Code-gated loops | back-edges between steps, `gate` chooser, `run-command` | only cap is `FlowEngine.MAX_STEP_EXECUTIONS = 1000`; `steps.X` is overwritten on every pass |
| Stored todos | `todo_write` / `todo_read` per chat and agent in the `StateStore` | owned by the model; flows cannot read or gate on it |
| Last tool calls only | scope strategy (offload, clear, summarize), mnemonic masking | counts turns, not tool calls; strategy is global, not per task |
| Searchable status | run history in `RunStore`, `history_recall` | `RunStore.save` replaces the record; recall is mnemonic-only and chat-only |
| Bounded runs | `limits`: `depth`, `questions`, `retries` | no time, iteration or token budget |
| Safe commands | `run-command` (`BuiltinActions.java`) | plain `ProcessBuilder` on the host, no sandbox, output only in the result |

## Design rules

1. Every state change made by a step is saved in the same `RunStore.save` as its journal entry. A crash between the
   two must not double-apply or lose a change.
2. Slots read state as journaled at that `step#occ`, not live state, so a resume renders the same prompts.
3. Model output that feeds state (snapshot summary, todo proposals) is journaled; a resume never calls the model again
   for it.
4. Status snapshots and their search index are files in the run's scratchpad. No SQL, no new store port.
5. Nothing commits to, resets or stashes the user's branch.

## Where the status files live

Tasks of one run already share one chat (`flow: NAME RUNID`). The status files go in that chat's scratchpad, at chat
level (not per agent), so every task of the run sees the same files:

| Layout | Path |
|---|---|
| CLI (`CwdLayout`) | `<cwd>/.jllm/scratchpad/<runChatId>/status/` |
| Web (`ChatDirLayout`) | `<X>/<runChatId>/.jllm/scratchpad/status/` |
| Remote sandbox | `/workspace/.jllm/scratchpad/status/` (chat scope) or `/workspace/<runChatId>/.jllm/scratchpad/status/` (user scope) |

Contents:

```
status/
  0001.json        snapshot of iteration 1 (never rewritten)
  0002.json
  ...
  index.jsonl      one line per snapshot: {n, step, occ, todoId, outcome, signature, terms:[...]}
  logs/
    test-0003.log  full output of a run-command, referenced by the snapshot
```

- Writes are atomic (temp file + move), like `RunStore.Files`.
- `index.jsonl` is append-only. `terms` are lowercased tokens from summary, todo content, decisions, blockers and the
  failure tail, deduplicated. Search is a scan of `index.jsonl` (AND over terms, newest first); runs are small enough.
- The run record keeps only the latest snapshot number and its content hash, so `{{status.latest}}` resolves without
  reading the directory, and a resume can verify the file was not lost.
- Known limit: the scratchpad is not backed up and, in the web, is deleted with the chat. The snapshot is also
  journaled in the run as a step result, so the run can still be inspected; only the search index is lost. If
  `status/` is missing on resume, the engine rebuilds it from the journal.

## Phases

### Phase 1: sandboxed `run-command`

- Run through the `SandboxExecutor` of the run's chat instead of `ProcessBuilder`. Same jail, network and resource
  rules as `bash`.
- Write the full output to `status/logs/<step>-<occ>.log`; the result keeps `exitCode`, `tail` (last N lines, `with.tail`
  default 40) and `log` (path).
- `with.timeoutMs`; a timeout gives `exitCode: -1` and `timedOut: true`.
- Tests: Windows and POSIX shells, timeout, log file written, jail refusal outside the work dir.

### Phase 2: bounded loops and iteration slots

- Per-step `maxVisits` and `onExhausted` (a step id). Exceeding `maxVisits` goes to `onExhausted`, or raises a `LIMIT`
  error to `onError` when unset.
- Slots from the existing `cur#occ` journal keys: `{{steps.X#n}}`, `{{steps.X.count}}`, `{{steps.X.prev}}` (the result
  before the latest).
- Flow-level `limits`: `wallClockMs`, `iterations` (total step executions, replaces the fixed 1000 when set, capped by
  it), `tokens` (Phase 6).
- Checked on save: `onExhausted` must exist; `maxVisits` must be positive.

### Phase 3: run todo list

Stored in `RunRecord.todos`, saved with the journal (rule 1).

Item: `{id, content, acceptance, status, attempts, evidence, parent}`; `status` is `open`, `active`, `blocked`, `done`.

Actions:

| Action | `with` | Effect |
|---|---|---|
| `todo-seed` | `from`: a slot to an array of `{content, acceptance}` | replaces an empty list; refuses a non-empty one |
| `todo-add` | `content`, `acceptance`, `after?` | adds an item |
| `todo-block` | `reason` | marks the active item blocked |
| `todo-complete` | `evidence`: slot to a journaled `run-command` result | refuses unless that result belongs to the active item's current attempt and has `exitCode == 0`; stores the evidence |

Chooser `todo-next`: outcomes `item` (marks the next open item active, `attempts + 1`) and `empty`. Optional
`with.maxAttempts`: an item over it is blocked and skipped.

Slots: `{{todos.current}}` (`.content`, `.acceptance`, `.attempts`), `{{todos.open}}`, `{{todos.done}}`, as journaled
at that occurrence (rule 2).

Agent side, inside flow tasks only:

- `todo_read` reads the run list (read-only).
- `todo_write` is replaced by `todo_propose {add:[...], split:{id, into:[...]}}`. Proposals are journaled and applied by
  the `todo-accept` action (code decides: dedupe, max items, no change to done items). The model never closes an item.

Outside flows `todo_write` / `todo_read` stay as they are.

### Phase 4: status snapshots

Action `snapshot`, written to the status directory above, also journaled as the step result.

Content, built by code except `summary`:

```json
{
  "n": 7, "runId": "...", "step": "snap", "occ": 7, "at": "2026-11-25T10:12:00Z",
  "todo": {"id": "t3", "content": "...", "attempts": 2},
  "done": ["t1", "t2"], "open": ["t3", "t4"], "blocked": [],
  "lastCommand": {"exitCode": 1, "tail": "...", "log": "logs/test-0007.log"},
  "diffStat": "3 files changed, 40 insertions(+), 12 deletions(-)",
  "diffHash": "sha256:...",
  "signature": "sha256:...",
  "decisions": [{"step": "gate", "outcome": "ko"}],
  "summary": "Parser handles nested lists; the empty-list case still fails."
}
```

- `summary`: a task named by `with.summaryTask` (cheap agent, `answer: "text"`, max length). Journaled (rule 3). If
  unset, no summary.
- `diffStat` / `diffHash`: `git diff --stat` and a hash of `git diff` run in the sandbox; empty when not a git work dir.
- `signature`: hash of exit code + normalized tail (timestamps, durations, hex addresses, temp paths and line numbers
  replaced by placeholders) + `diffHash`.
- Slots: `{{status.latest}}` (whole object), `{{status.latest.summary}}`, `{{status.diff}}` (fields that changed
  since the previous snapshot).

Tools (READ_ONLY, available to flow tasks and to normal chats for the user's own runs):

- `status_search {query, runId?, flow?, limit?}`: scans `index.jsonl` of the matching runs; returns `{runId, n, step,
  summary}` lines.
- `status_read {runId, n?}`: one snapshot file; latest when `n` is missing.

Runs screen (jllm-web): timeline of snapshots per run, opened from the run page.

### Phase 5: stall chooser

Chooser `progress`, `with.window` (default 3). Outcomes `ok` / `stalled`.

`stalled` when, over the last `window` snapshots of the same todo, the signature repeats, the diff hash does not change,
and no item was closed. Detail journaled with the decision (which snapshots matched).

### Phase 6: token budget

- `ModelGateway` returns usage with the answer; `StepRunner` adds it to `RunRecord.usage` (input, output, cached).
- `limits.tokens` raises `LIMIT` to `onError` when exceeded. No cost limit (price tables go stale).

### Phase 7: re-entry from status

When a task is restarted after a crash, its prompt gets `{{status.latest}}` and `{{todos.current}}` (already in the
task prompt when the flow uses them) plus a short "resumed after interruption at step X" line. The task's chat history
is not replayed.

### Phase 8: per-task context policy

Task field `"context": {"keepLastToolCalls": 6, "offloadChars": 8000, "maxTurns": 40}`.

- Window counted in tool calls: last N tool_use / tool_result pairs kept verbatim; older pairs become a one-line
  receipt with the offload path. A pair is never split.
- Implemented as a scope-strategy option, passed through `ModelCall` so each task gets its own setting.

### Phase 9: checkpoint / rollback

Sandbox work dirs only (refused for a host work dir).

- `checkpoint`: `git stash create` (or `git write-tree` + `commit-tree` when clean) into `refs/jllm/runs/<runId>/<n>`,
  linked to the snapshot number. No branch, index or stash list change.
- `rollback {to: "last-green" | n}`: `git read-tree -u --reset` from that ref, then a new snapshot recording the
  rollback.
- "Green" = a snapshot whose last command had `exitCode == 0`.

## Order and size

| Phase | Size | Depends on |
|---|---|---|
| 1 sandboxed run-command | S | none |
| 2 bounded loops, iteration slots | S | none |
| 3 run todo list | M | 1 (evidence) |
| 4 status snapshots, search tools | M | 1, 3 |
| 5 stall chooser | S | 4 |
| 6 token budget | S–M | 2 |
| 7 re-entry from status | S | 3, 4 |
| 8 per-task context policy | L | none |
| 9 checkpoint / rollback | M | 4 |

## Tests

- Engine: resume after a crash between every pair of steps in the sample flow gives the same journal and the same
  todo list (rule 1, 2).
- Todo: `todo-complete` refused without evidence, with evidence of another item, with evidence of an older attempt,
  with `exitCode != 0`.
- Status: files are append-only; `index.jsonl` rebuild from the journal equals the original; search on Windows paths
  and line endings.
- Stall: signatures equal across runs that differ only in timestamps and temp paths.
- All tests without a model (scripted `ModelGateway`) and without Docker, except the sandbox integration tests already
  gated as such.

## Example: dark factory

A lights-out pipeline: specs go in, verified changes come out on a branch for a human to review. Nobody is asked
anything during a run (`unattended`); the only human touch points are the input spec and the final review of the
branch.

Assumptions: the work dir is a sandboxed clone; the repository has `./build.sh` (or `build.cmd`) and per-item
acceptance commands; the agents `planner`, `coder`, `reviewer` and `scribe` exist.

```json
{
  "name": "dark-factory",
  "start": "plan",
  "unattended": true,
  "limits": { "retries": 1, "wallClockMs": 14400000, "iterations": 400, "tokens": 4000000 },
  "tasks": {
    "plan": {
      "agent": "planner",
      "prompt": "Spec:\n{{input.spec}}\n\nSplit it into small items. Each item needs a shell command that proves it is done.",
      "answer": { "todos": "array" }
    },
    "implement": {
      "agent": "coder",
      "context": { "keepLastToolCalls": 6, "offloadChars": 8000, "maxTurns": 40 },
      "prompt": "Item {{todos.current.id}} (attempt {{todos.current.attempts}}): {{todos.current.content}}\nDone when this passes: {{todos.current.acceptance}}\n\nLatest status:\n{{status.latest}}\n\nUse status_search for earlier attempts. Use todo_propose if the item must be split.",
      "answer": "text"
    },
    "review": {
      "agent": "reviewer",
      "prompt": "Review the change for item {{todos.current.id}}: {{todos.current.content}}\nDiff stat: {{status.latest.diffStat}}",
      "answer": { "ok": "boolean", "issues": "array" }
    },
    "summarize": {
      "agent": "scribe",
      "prompt": "In two sentences, what changed and what still fails:\n{{status.diff}}",
      "answer": "text"
    },
    "report": {
      "agent": "scribe",
      "prompt": "Write the hand-off note for the reviewer. Done: {{todos.done}}. Blocked: {{todos.open}}. Last status: {{status.latest}}",
      "answer": "text"
    }
  },
  "steps": {
    "plan":   { "type": "task", "task": "plan", "next": "seed" },
    "seed":   { "type": "action", "action": "todo-seed", "with": { "from": "{{steps.plan.todos}}" }, "next": "base" },
    "base":   { "type": "action", "action": "checkpoint", "next": "pick" },

    "pick":   { "type": "decide", "by": "java", "chooser": "todo-next", "with": { "maxAttempts": 4 },
                "outcomes": { "item": "work", "empty": "build" } },

    "work":   { "type": "task", "task": "implement", "next": "accept", "maxVisits": 60, "onExhausted": "report" },
    "accept": { "type": "action", "action": "todo-accept", "next": "test" },
    "test":   { "type": "action", "action": "run-command",
                "with": { "command": "{{todos.current.acceptance}}", "timeoutMs": "600000" }, "next": "snap" },
    "snap":   { "type": "action", "action": "snapshot", "with": { "summaryTask": "summarize" }, "next": "gate" },
    "gate":   { "type": "decide", "by": "java", "chooser": "gate",
                "with": { "from": "steps.test", "field": "exitCode", "type": "exitCode", "map": { "0": "ok", "*": "ko" }, "fallback": "ko" },
                "outcomes": { "ok": "rev", "ko": "stall" } },

    "rev":    { "type": "task", "task": "review", "next": "revgate" },
    "revgate":{ "type": "decide", "by": "java", "chooser": "gate",
                "with": { "from": "steps.rev", "field": "ok", "type": "boolean", "map": { "true": "ok", "*": "ko" }, "fallback": "ko" },
                "outcomes": { "ok": "close", "ko": "work" } },
    "close":  { "type": "action", "action": "todo-complete", "with": { "evidence": "steps.test" }, "next": "keep" },
    "keep":   { "type": "action", "action": "checkpoint", "next": "pick" },

    "stall":  { "type": "decide", "by": "java", "chooser": "progress", "with": { "window": 3 },
                "outcomes": { "ok": "work", "stalled": "undo" } },
    "undo":   { "type": "action", "action": "rollback", "with": { "to": "last-green" }, "next": "block" },
    "block":  { "type": "action", "action": "todo-block", "with": { "reason": "stalled: {{status.latest.summary}}" }, "next": "pick" },

    "build":  { "type": "action", "action": "run-command", "with": { "command": "{{input.buildCommand}}", "timeoutMs": "1800000" }, "next": "final" },
    "final":  { "type": "action", "action": "snapshot", "with": { "summaryTask": "summarize" }, "next": "fgate" },
    "fgate":  { "type": "decide", "by": "java", "chooser": "gate",
                "with": { "from": "steps.build", "field": "exitCode", "type": "exitCode", "map": { "0": "ok", "*": "ko" }, "fallback": "ko" },
                "outcomes": { "ok": "report", "ko": "report" } },

    "report": { "type": "task", "task": "report", "next": "done" },
    "done":   { "type": "finish", "result": {
                  "note": "{{steps.report}}",
                  "status": "{{status.latest}}",
                  "done": "{{todos.done}}",
                  "open": "{{todos.open}}",
                  "checkpoint": "refs/jllm/runs/{{runId}}" } }
  },
  "onError": {
    "start": "save",
    "steps": {
      "save": { "type": "action", "action": "snapshot", "next": "end" },
      "end":  { "type": "finish", "outcome": "recovered", "result": { "why": "{{error.kind}}: {{error.message}}", "status": "{{status.latest}}" } }
    }
  }
}
```

How it runs:

1. `plan` turns the spec into items with acceptance commands; `todo-seed` stores them in the run; `checkpoint` marks
   the starting point.
2. Per item: `implement` sees only the item, its attempt number and the latest status, never the earlier chat. It can
   search older snapshots (`status_search`) and propose splits (`todo_propose`, applied by `todo-accept`).
3. The acceptance command runs in the sandbox; its full log goes to `status/logs/`; `snapshot` writes `status/NNNN.json`
   and indexes it.
4. Exit code 0 and a passing review close the item with the command result as evidence, then checkpoint. A failure
   goes to `progress`: still moving, try again; stuck for 3 snapshots, roll back to the last green checkpoint and
   block the item.
5. `todo-next` blocks any item over 4 attempts. `maxVisits` on `work`, `iterations`, `wallClockMs` and `tokens` bound
   the whole run; any of them ends in `report` or in `onError`, which still writes a final snapshot.
6. When the list is empty, the full build runs, a last snapshot is written and `report` writes the hand-off note. The
   result points to the checkpoint refs; a human reviews them and makes the branch.

Running several factories at once: one run per spec, each with its own chat, sandbox and `status/` directory;
`status_search` without `runId` searches across all of the user's runs (for example "who already fixed the date
parser").

