# jllm: to-do list

Priority × Size = Weight. Priority: High 3, Medium 2, Low 1. Size: S 1, M 2, L 3.
Estimates are agent time for code and unit tests, without test runs or review.

Status: updated 2026-12-01. Item 7 (Micrometer/OpenTelemetry) is done — `jllm-micrometer-spring-starter` and `jllm-otel-spring-starter` now ship under `web/`. Nothing else below is implemented yet.

| # | Item | Priority | Size | Weight | Estimate |
|---|---|---|---|---|---|
| 1 | Synchronous one-shot run API | High | S | 3 | ~15 min |
| 2 | Harness Spring Boot starter | High | M | 6 | ~35 min |
| 3 | Sub-agent fan-out timeout | High | S | 3 | ~15 min |
| 4 | Eval as a library API | Medium | L | 6 | ~60 min |
| 5 | JSON Schema answer type for flow tasks | Medium | M | 4 | ~25 min |
| 6 | Standalone task definitions | Medium | M | 4 | ~30 min |
| 7 | ~~Micrometer / OpenTelemetry module~~ (done) | Low | M | 2 | ~25 min |
| 8 | Model-requested turn extension | Low | M | 2 | ~25 min |
| 9 | Gemini grounding (Google Search) | Low | S | 1 | ~15 min |
| 10 | Unattended users with tool whitelists | Medium | M | 4 | ~60 min |

Items 1, 3, and 10 touch the same run and sub-agent path. Doing them together saves time.

---

## 1. Synchronous one-shot run API

`AgentHarness.start(chatId, text)` is void and asynchronous. Callers must subscribe to events and assemble the answer themselves.

- Add `execute(agentConfig, prompt)`.
- It starts a fresh chat, waits for the run, and returns the final text, status, and usage.
- Statuses: `OK`, `TURN_LIMIT`, `TIMEOUT`, `DENIED`, `ERROR`.

## 2. Harness Spring Boot starter

Only the web API has starters (`jllm-web-spring-starter`, `jllm-sql-spring-starter`). Harness wiring is a copy-paste recipe in `docs/getting-started/spring-boot.md` (Path B).

- Add `jllm-harness-spring-starter`.
- Add a typed `jllm.harness.*` properties record.
- Add auto-configured beans.

## 3. Sub-agent fan-out timeout

`SubAgentTool` runs tasks in parallel with no timeout.

- Add a per-batch timeout and a per-sub-agent timeout.
- A timeout cancels the sub-agent.

## 4. Eval as a library API

`jllm-eval` contains only tests and scripts, with no `src/main`.

- Move the runner, judges, and report types into a main package, or into `jllm-commons`.
- Services must be able to use them without depending on the test module.

## 5. JSON Schema answer type for flow tasks

Flow tasks enforce typed answers (`string`, `number`, `boolean`, `array`, `object`, optional fields) and retry on a wrong shape.

- Add JSON Schema as an alternative answer type.
- Use the same retry on validation failure.
- Decide whether plain chat also needs answer validation.

## 6. Standalone task definitions

Flow tasks are declarative (slots, typed answers, `before`/`after`/`instead` actions), but they only exist inside a flow file.

- Add a reusable task catalogue outside a flow file.
- Give it a version field and a `{{var}}` templating convention.
- Add a run API that executes one task without writing a flow.

## 7. Micrometer / OpenTelemetry module — done

Shipped as `jllm-micrometer-spring-starter` and `jllm-otel-spring-starter` under `web/`, each with an auto-configuration class and tests. Core stays dependency-free.

## 8. Model-requested turn extension

Today: hard `maxTurns` limit, stuck detection, and verify-on-stop re-entries (max 3).

- Add an opt-in tool that lets the model request more turns.
- Cap the total extensions and the turns per extension.
- Only do this if long non-interactive tasks need it.

## 9. Gemini grounding (Google Search)

- Add a grounding option on the Gemini client.
- Only needed if Gemini is a target provider.
- Web search and fetch in `jllm-webbrowse` are a different mechanism and do not cover this.

## 10. Unattended users with tool whitelists

Goal: an "automated user" that runs without a human, with an explicit whitelist of tools. Some tools may run in an isolated `run_js`.

### What exists already

- `User` and `Role` (`core/jllm-harness/.../identity/`).
- `Role.tools`: tool name patterns, which is the whitelist.
- `Role.approval`: `ask` or `off`. `off` skips every prompt, which is too broad for this use.
- `Role.toolPermissions`: per-tool `allow` / `ask` / `deny`.
- `Role.sandbox`.
- `ApprovalService`, `PermissionGate`, `UserPolicy`, `UserPolicyResolver`.
- `run_js` (GraalJS, off in the jars). Inner calls from scripts are tracked via `ToolContext.parent` and capped by `innerCallsPerTurn`.
- Workflow flows already have an `unattended` flag (`plugins/jllm-workflows`), which rejects question-asking steps.

### To build

1. **Unattended flag on the user or role.** For example, user `svc-invoice-bot` on role `invoice-bot`.
2. **New approval mode `whitelist`.** Tools in `Role.tools` run without a prompt. Any other tool is denied, not asked. This replaces `ask` for unattended users.
3. **`run_js` only in a sandbox.** For an unattended role, `run_js` is allowed only when `Role.sandbox` is configured. Otherwise the role fails validation at load time.
4. **Whitelist applies to script calls.** Inner calls from `run_js` go through the same whitelist.
5. **Run API.** `execute(userId, prompt)` returns final text, status, usage, turn count, and the list of tool calls made. Statuses: `OK`, `TURN_LIMIT`, `TIMEOUT`, `DENIED`, `ERROR`.
6. **Limits.** Turn budget and wall-clock timeout.
7. **Validation at load time.** Reject an unattended role with `approval: ask`, a question tool in `tools`, or `run_js` without a sandbox.
8. **Tests.**
   - A whitelisted call runs.
   - A non-listed call is denied.
   - A `run_js` inner call to a non-listed tool is denied.
   - An unattended role with `run_js` and no sandbox fails validation.
   - The turn limit and the timeout each produce the right status.

### Decisions taken

- The unit is a named unattended user, not a bare role name.
- The whitelist covers all tool types (built-in, MCP, REST), since `Role.tools` matches by pattern.
- `run_js` is allowed only in a sandbox.

### Open checks

- What the GraalJS context can reach: host classes, filesystem, network. Whether `Role.sandbox` applies to it.
- Whether inner `run_js` calls pass through the approval gate today.

### Estimate

About 60 minutes of agent time, touching `identity/`, `permission/`, `agent/`, and the run API.
