# Embed JLLM in Java

The shortest path from nothing to an agent that calls your code. For a Spring Boot application see
[Spring Boot](spring-boot.md).

## 1. Dependency

Java 21, Maven coordinates `org.kendar.llm:jllm-harness`. Build from source with
`mvn -pl libs/core/jllm-harness -am package` or take the released artifact ([PUBLISHING](../reference/publishing.md)).

## 2. Build a harness

```java
AgentHarness h = new AgentHarnessBuilder()
    .modelClient(ModelClients.anthropic(AnthropicSettings.defaults(System.getenv("ANTHROPIC_API_KEY")), mapper))
    .tools(List.of(myTool))                      // your Java code as tools
    .settings(Path.of("harness.json"))           // MCP servers and REST APIs
    .approvalPolicy(ToolApprovalPolicy.byKind()) // who may do what without asking
    .systemPrompt("You work on the billing system. Never refund over 100 EUR without asking.")
    .build();
```

Other providers: `ModelClients.from(settings, mapper)` for any OpenAI-compatible endpoint, and
`ModelClients.ollama("llama3.1", mapper)` for a local model.

## 3. Run a chat

```java
String chatId = h.sessions().create(null).chatId();
h.subscribe(chatId, 0, ev -> push(ev));          // text, tool_call, approval_request, ...
h.start(chatId, "Why was invoice 4711 charged twice?");
```

`start` returns at once; the run is on a virtual thread and reports through events. Any front end (a web socket, a
desktop UI, a queue) can follow it, answer approvals and cancel.

### Run one task and wait

`start` is for chats with a front end. A service that only wants an answer calls `execute`:

```java
RunResult r = h.execute(RunRequest.of("batch-bot", null, "Summarize the open invoices", 20, Duration.ofMinutes(5)));
// r.status(): OK, TURN_LIMIT, TIMEOUT, DENIED or ERROR; r.text(), r.usage(), r.turns(), r.toolCalls()
```

`RunRequest.of(user, agent, prompt, maxTurns, timeout)` names a user (their role's tools and permissions apply; the chat
is theirs) or an agent definition from the settings, or both; `maxTurns` null takes the harness `maxTurns`; the timeout
is required and positive. `execute` starts a fresh chat, waits and returns `RunResult(text, status, usage, turns,
toolCalls)`. The full constructor adds `system` (text before the prompt), `tools` (null = the agent's own, `[]` = one
plain completion, `["*"]` = every tool the role allows), `approved` (tools the user already allowed), `approvals`
(`DENY`, the default, or `COLLECT`), `title` (runs of one user and title share a chat) and `toolLimit` (a `ToolLimit`: tool name patterns the run is further narrowed to and tools switched off, on top of the role; enforced for the run's sub-agents and script calls too; null = none; the flow engine sets it from a flow's `allowedTools`). The same call is the
`AgentRuns` service that plugins find in `registrar.services()`; flow tasks run through it.

- Nobody can answer a question during the run: with `Approvals.DENY` a tool call that would ask is denied, the model gets
  `denied: unattended run, no one can approve <tool>` and goes on. Use a role with `approval: whitelist` for the tools
  the task may use without a question ([roles](../enterprise/identity-and-access.md)). With `Approvals.COLLECT` the call
  is not run and is listed with outcome `APPROVAL_REQUIRED`; the run ends `DENIED`, `r.approvalsNeeded()` names the tools,
  and the caller asks its user and runs again with them in `approved`.
- `OK`: the agent gave its final answer; denials it recovered from are listed in `toolCalls` (outcome `DENIED`).
  `DENIED`: the run ended because of a denial (its last call was denied and it did not complete, or it never got a call
  through). `TURN_LIMIT`: `maxTurns` ran out; the model cannot raise a budget the caller set. `TIMEOUT`: the wall clock
  passed; the run is cancelled, sub-agents and scripts included. `ERROR`: failure, cut-off, refusal or a stuck loop
  (`text` holds the failure message when the agent produced none). A user without a credential for the model is not a
  status: `execute` throws `LoginRequiredException`.
- Each entry of `toolCalls` is `(tool, OK|ERROR|DENIED|APPROVAL_REQUIRED, inner)`; `inner` marks a call a `run_js`
  script made.

## 4. Give it tools

| Source | You write |
|---|---|
| Your Java code | a `HarnessTool` or `SimpleTool` with a lambda |
| MCP servers | a `mcpServers` entry in the settings file |
| REST APIs | a `restApis` entry: an OpenAPI URL and allowed paths |

```java
HarnessTool sql = new SimpleTool("db_query",
    "Run a read-only SQL query against the reporting database. Returns CSV, at most 500 rows.",
    SimpleTool.schema("sql", "SELECT statement", "limit:integer?", "Row limit (default 100)"),
    "Db", ToolKind.READ_ONLY,
    (ctx, in) -> reporting.query(in.path("sql").asText(), in.path("limit").asInt(100)));
```

Details: [TOOLS](../guides/tools.md), [MCP and REST](../guides/mcp.md).

## 5. Decide what needs a human

Mark each tool `READ_ONLY`, `FILE_EDIT` or `OTHER`. `byKind()` asks for everything that is not read-only. Your UI
receives an `approval_request` event with a preview and answers with `resolveApproval(...)`. Add `deny` rules in the
settings for what must never run.

## 6. Production ports

Defaults are in memory. Replace what you need: `ChatSessionStore`, `SubAgentRunLog`, `StateStore`, `TokenStore`,
`HarnessMetrics`, `SandboxExecutor` (build it with `SandboxFactory`: a `Layout` plus the local or the container runner). See [EXTENDING](../guides/extending.md) and the
[harness README](../../libs/core/jllm-harness/README.md#embedding).

## Next

[Security model](../enterprise/security-model.md) · [Deployment](../enterprise/deployment.md) ·
[Flows](../guides/workflow.md) · [USAGE reference](../reference/usage.md)
