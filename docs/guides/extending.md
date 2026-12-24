# Extending the harness

Every extension point is a plain Java interface passed to `new AgentHarnessBuilder()`. No framework, no reflection.

```mermaid
flowchart LR
    B["AgentHarnessBuilder"]
    B --- T["tools(List&lt;HarnessTool&gt;)"]
    B --- H["hook(event, Hook) / before*/after*"]
    B --- P["plugin(HarnessPlugin)<br/>tools + hooks + /commands"]
    B --- AP["approvalPolicy(ToolApprovalPolicy)"]
    B --- MC["modelClient / fastModelClient(ModelClient)"]
    B --- CS["contextStrategy(ContextStrategyFactory)"]
    B --- ST["sessionStore / subAgentRunLog / mnemonicStore / stateStore"]
    B --- SB["sandbox(SandboxExecutor)"]
    B --- ME["metrics(HarnessMetrics)"]
    B --- SE["settings(file or HarnessSettings)<br/>MCP, REST, skills, agents, instructions"]
```

| Section | Extension |
|---|---|
| [1](#1-tools) | tools |
| [2](#2-hooks) | hooks |
| [3](#3-plugins-and-slash-commands) | plugins and slash commands |
| [4](#4-approval-policy) | approval policy |
| [5](#5-model-providers) | model providers |
| [6](#6-sub-agent-types) | sub-agent types |
| [7](#7-context-strategy) | context strategy |
| [8](#8-persistence) | persistence |
| [9](#9-sandbox) | sandbox |
| [10](#10-metrics-and-pricing) | metrics and pricing |
| [11](#11-prompts) | prompts |
| [12](#12-testing) | testing |
| [13](#13-web-storage) | web storage (users, roles, skills, sign-in sessions, settings, tokens) |

External tools without code: [MCP and REST APIs](mcp.md). Instructions without code: [SKILLS](skills.md).

## Jars to import

All artifacts: group `org.kendar.llm`, version `2.2.0-jllm` (`mvn install` from the root puts them in the local
repository; JDK 21).

| Artifact | Contains | Import when |
|---|---|---|
| `jllm-commons` | `HarnessTool`, `ToolContext`, `ToolKind`, `HarnessPlugin`, hooks, shared records | writing a plugin (scope `provided`: the host supplies it) |
| `jllm-harness` | `AgentHarness`, `AgentLoop`, model clients, sessions, settings, context, sandbox | embedding the harness (brings `jllm-commons`, `jllm-fs`, `jllm-webbrowse` and the `jllm-harness-*`, `jllm-mcp*`, `jllm-restapi` modules, all shaded into its jar) |
| `jllm-harness-llm-anthropic`, `-llm-openai`, `-llm-openai-responses`, `-llm-google`, `-llm-fake`, `-llm-litellm` | the model clients (`ModelClientProvider`); `-llm-fake` is the offline [fake provider](fake-provider.md), `-llm-litellm` the [LiteLLM](litellm.md) client and key provisioning; `-llm-google` is the native Gemini client and also holds the `Google` tools, [README](../../libs/core/jllm-harness-llm-google/README.md) | brought by `jllm-harness` |
| `jllm-fs` | file tools (read, write, edit, grep, remote files) | only with the tools and no harness |
| `jllm-webbrowse` | web search and fetch tools | only with the tools and no harness |
| `jllm-mcp`, `jllm-mcp-http`, `jllm-mcp-stdio`, `jllm-restapi` | MCP and REST API tool providers | only with the tools and no harness |
| `jllm-test-support` | `HarnessTestSupport`: `ScriptedModel`, `text`, `json`, `tool`, `config` ([12](#12-testing)) | tests (scope `test`) |
| `jllm-web-commons` | the web API handlers (chat, files, sign-in, users) and the `Gate`, no Spring; its storage interfaces are in jllm-harness ([13](#13-web-storage)) | mounting the API on another web framework |
| `jllm-cluster` | the cluster ports (`ExpiringStore`, `SharedCounters`, `LeaseLock`, `ClusterEvents`, `ClusterSignals`), the `Cluster` facade, the in-memory implementation and the contract tests (test jar) | coordinating several web nodes, or writing another backend |
| `jllm-snapshot` | the workspace snapshot store port (`WorkspaceSnapshotStore`: save, restore, list, delete, retention), encryption with the operator's key (`SnapshotKeys`), the local folder, S3-compatible and restic implementations, the step links port (`SnapshotLinks`) and the contract tests (test jar) | where container workspaces are kept, or writing another backend ([sandbox guide](sandbox.md#workspace-snapshot-store)) |
| `jllm-cluster-redis`, `jllm-cluster-redis-spring-starter` | the Redis implementation (Lettuce) and its starter, selected by `jllm.cluster=redis` ([README](../../libs/frameworks/jllm-cluster-redis-spring-starter/README.md)) | running several web nodes |
| `jllm-web-spring-starter` | Spring Boot controllers, interceptors and auto-configuration over `jllm-web-commons` | building a web front end with its own sign-in and storage |
| `jllm-web` | the web application (file stores, cookie sign-in, admin) | running it, or as a starting point for your own |

A plugin jar (loaded from the plugin directory by the CLI and the web app):

```xml
<dependency>
    <groupId>org.kendar.llm</groupId>
    <artifactId>jllm-commons</artifactId>
    <version>2.2.0-jllm</version>
    <scope>provided</scope>
</dependency>
<dependency>
    <groupId>org.kendar.llm</groupId>
    <artifactId>jllm-harness</artifactId>
    <version>2.2.0-jllm</version>
    <scope>test</scope>
</dependency>
<dependency>
    <groupId>org.kendar.llm</groupId>
    <artifactId>jllm-test-support</artifactId>
    <version>2.2.0-jllm</version>
    <scope>test</scope>
</dependency>
```

Package third-party libraries into the plugin (`jar-with-dependencies`, as `libs/plugins/jllm-pdf` does); never the `jllm-*`
jars. A library too large, too delicate or under terms you do not want to redistribute can be left to the host instead, as
`libs/plugins/jllm-js` does with GraalJS: declare it `provided` (in the plugin and in every host that runs it: `jllm-cli`,
`jllm-web`, `jllm-eval`), ship it outside the jars (the release puts GraalJS in `lib-ext/`, see the
[js guide](js.md#enabling)), probe it at install time, log one WARN and register nothing when it is missing; the plugin
class itself must not reference its types. An application embedding the harness depends on `jllm-harness` (compile scope); a web
application on `jllm-web-spring-starter`.

## 1. Tools

```java
public interface HarnessTool {
    String name();                 // [a-zA-Z0-9_-]{1,64}, unique in the harness
    String description();          // what the model reads to decide when to call it
    JsonNode inputSchema();        // JSON Schema of the input object
    String group();                // e.g. "Files", "Db/Query"; unit of selection and of /tools toggles
    ToolKind kind();               // READ_ONLY, FILE_EDIT, OTHER: drives approval
    String execute(ToolContext ctx, JsonNode input) throws Exception;
    default String preview(ToolContext ctx, JsonNode input) { return input.toString(); } // approval dialog
}
```

`SimpleTool` covers most cases:

```java
HarnessTool sql = new SimpleTool("db_query",
        "Run a read-only SQL query against the reporting database. Returns CSV, at most 500 rows.",
        SimpleTool.schema(
                "sql", "SELECT statement",
                "limit:integer?", "Row limit (default 100)"),   // name[:type][?] , description
        "Db", ToolKind.READ_ONLY,
        (ctx, in) -> reporting.query(in.path("sql").asText(), in.path("limit").asInt(100)));

AgentHarness h = new AgentHarnessBuilder().modelClient(client).tools(List.of(sql)).build();
```

Group several tools in a `HarnessToolSet` (`List<HarnessTool> tools()`), as the built-ins do.

### What `execute` gets

| `ToolContext` field | Use |
|---|---|
| `chatId` | scope per-chat state |
| `workDir` | root of the path jail; use `FileSystemAgentTools.jail(ctx, path)` / `jailWrite(ctx, path)` for paths |
| `scratchDir` | per chat and agent, always writable |
| `readOnlyWork` | true in plan mode: do not change `workDir` |
| `mode` | permission mode of the calling agent |
| `toolUseId` | id of this call |
| `run` | `sink()` to emit extra events, `cancelled()` to stop long work, `contextKey()` |

Rules the loop applies around it:

- A thrown exception becomes an error result (`Error: <message>`); the run continues. Throw with a message the model
  can act on.
- Output over `output.toolMaxChars` (30000) is cut. Keep results short and structured; page large data.
- All tool calls of one response run concurrently: `execute` must be thread-safe.
- Cancel interrupts the thread; honor interrupts in blocking code.
- `kind` is a promise. A `READ_ONLY` tool never asks and is given to read-only sub-agents (`explore`, `plan`).
- Name, description and schema are part of the cached prompt prefix: keep them constant. A description computed from
  state (like `skill`) changes the prefix whenever the state changes.
- The tool must be in a group the chat has. With more than `toolBatchThreshold` (12) tools the selector picks groups
  on the first message; `coreGroups` (`Files`, `Shell`) are always included. Add your group with
  `config.withCoreGroups(Set.of("Files", "Shell", "Db"))` if it must always be there.
- The input is checked against `inputSchema()` before `execute` runs (see [TOOLS §5](tools.md#5-one-tool-call)), so
  declare `required` and types accurately. Add a rule of your own (a path allow-list, a value range) with
  `builder.addToolInputValidator((tool, input, mode) -> ...)`, or swap the whole check with `toolInputValidator(...)`.
  The validator returns the input to use and a list of problems; it must not modify the input it receives.

## 2. Hooks

```java
@FunctionalInterface
public interface Hook { HookResult run(HookContext ctx) throws Exception; }
```

| Event | Fires | `ctx` fields | Can |
|---|---|---|---|
| `USER_PROMPT` | user message, before anything | `text` | deny (prompt dropped, warning), add context to the message |
| `PRE_AGENT` | main agent start, every sub-agent start | `agent`, `text` (prompt) | deny (main: no run; sub-agent: its `task` entry fails) |
| `PRE_LLM` | before every model call | `agent` | deny (run ends with an error; log stays valid) |
| `POST_LLM` | after every model call | `agent`, `text`, `isError`, `durationMs`, `usage` (null on failure) | observe |
| `PRE_TOOL` | before the permission check | `tool`, `input` | deny, rewrite input, add context to the result |
| `POST_TOOL` | after the tool ran | `tool`, `input`, `output`, `isError`, `durationMs` | add context to the result |
| `POST_AGENT` | agent end, also on failure | `agent`, `text` (answer or error), `isError` | observe |
| `ROLE_CHANGED` | the web sign-in changed a user's role ([IdP role mapping](../enterprise/idp-role-mapping.md)); no chat | `input` (`user`, `from`, `to`, `group`, `reason`), `text` (summary) | observe (audit) |
| `AUDIT` | an admin changed a security-relevant setting, or a sandbox container changed state ([sandbox guide](sandbox.md#audit-and-metrics)); no chat | `input` (`action`, `actor`, `target`, `detail`), `text` (summary) | observe (audit) |
| `STOP` | an agent (main or sub-agent) is about to finish; once per attempt; not in plan mode or on cancel | `agent` (`main` or the sub-agent label `"<type> #<n>"`), `text` (final answer), `attempt` (1, 2, ...) | veto with `HookResult.continueWith(message)`: the agent is told the message and keeps working |

```mermaid
sequenceDiagram
    participant L as AgentLoop
    participant H as Hooks
    participant SA as sub-agent (inside task)
    L->>H: USER_PROMPT
    L->>H: PRE_AGENT (main)
    loop each model call
        L->>H: PRE_LLM
        L->>H: POST_LLM
        loop each tool call
            L->>H: PRE_TOOL
            opt tool = task
                SA->>H: PRE_AGENT (type) / PRE_LLM / POST_LLM / PRE_TOOL ... / POST_AGENT
            end
            L->>H: POST_TOOL
        end
    end
    L->>H: STOP (main, again after each continueWith re-entry)
    L->>H: POST_AGENT (main)
```

Chain semantics (`Hooks.run`): hooks run in registration order; the first denial stops the chain; input rewrites
chain (each hook sees the previous rewrite); added context is joined with newlines, `continueWith` messages with blank
lines; a hook that throws is logged and skipped.

**Verify on stop.** A `STOP` hook that returns `HookResult.continueWith(message)` keeps the agent working: the loop
appends "The stop check failed. Fix the problem and finish again. If it cannot be fixed with what you have, stop and say what is missing; do not invent files or content." and the message as a user message, sends
`verify_failed`, and calls the model again. After `loop.verify.maxReentries` (default 3) re-entries, or the same
message twice in a row, the run ends `UNVERIFIED` (a sub-agent reports status `unverified`). Existing `STOP` hooks
that assumed the main agent should check `ctx.agent()`. A test run needs no code: `hooks.stop` in the settings
([USAGE](../reference/usage.md#verify-on-stop)) registers a `CommandStopHook`. An LLM judge is a plugin `STOP` hook that asks the
fast model and returns `continueWith` with its objection. `RunGuards.changedInRun(chatId, agent)` (via `loop.guards()`) tells a hook
whether a tool that changes things ran in the run. A `PRE_TOOL` denial is reported to the model as `Denied by a hook: <reason>`, followed by an
instruction not to work around it with another tool and to report it to the user instead.

The settings that drive the stop check can be watched for changes during a run: `builder.verificationSource(source)`
fingerprints `hooks.stop` and `loop.verify` of the source's layers at the start of a run and when it stops; a
difference ends the run `UNVERIFIED` with a `verification_drift` event and the check does not run (the CLI does this; see
[USAGE](../reference/usage.md#verify-on-stop)). A user cancel is never a failed attempt: it does not count against
`loop.verify.maxReentries` or the turn budget and its output is not shown to the next attempt. With
`loop.completion.structured` the main agent ends with a JSON `{status, summary}` and the loop emits `completion`
(`status`, `summary`, `outcome`, `verified`, `tainted`; [USAGE](../reference/usage.md#structured-completion)).

```java
builder.beforeToolCall(ctx -> ctx.tool().equals("bash") && ctx.input().path("command").asText().contains("rm -rf")
                ? HookResult.deny("destructive command") : HookResult.allow())
       .beforeToolCall(ctx -> ctx.tool().equals("web_fetch")
                ? HookResult.modifyInput(((ObjectNode) ctx.input().deepCopy()).put("url", proxied(ctx.input())))
                : HookResult.allow())
       .afterToolCall(ctx -> ctx.isError() ? HookResult.addContext("Hint: check the path with glob first.")
                : HookResult.allow())
       .afterLlmCall(ctx -> { audit.log(ctx.chatId(), ctx.agent(), ctx.text()); return HookResult.allow(); });
```

### Tracing

`durationMs` and `usage` on `POST_LLM` / `POST_TOOL` are all a tracing adapter needs; the harness has no tracing
dependency. Three plugins built on these hooks ship in `libs/plugins/`; all are optional and listed and enabled under
`plugins` in the settings like any plugin (`"trace": {"enabled": true}`):

| Plugin (id) | What it does |
|---|---|
| `jllm-trace` (`trace`) | One JSONL file per run (one user turn of the main agent) in `<dir>/<chatId>/<start>_<runId>.jsonl`: `run_start`, `agent_start`, `llm` (duration, tokens, error), `tool` (tool, duration, error), `agent_end`, with the agent depth. `dir` is `plugins.trace.settings.dir`, else `~/.jllm/trace`. `/trace` prints the last run of the chat, `/trace list` the runs, `/trace <runId>` one of them; `TraceReader` (`runs`, `last`, `find`, `read`, `format`) reads the files from code. No dependency beyond the harness. |
| `jllm-otel` (`otel`) | OpenTelemetry API spans: `invoke_agent <agent>` (a sub-agent is a child of the agent that started it), and under the running agent `chat` (model call) and `execute_tool <tool>`, back-dated by `durationMs`. Attributes `gen_ai.operation.name`, `gen_ai.agent.name`, `gen_ai.tool.name`, `gen_ai.usage.input_tokens` / `output_tokens`, `jllm.usage.cache_*_tokens`, `jllm.usage.reasoning_tokens`, `jllm.usage.cost_usd`, `jllm.usage.unpriced`, `jllm.chat.id`, `error.type`; status ERROR on failure. `new OtelPlugin(openTelemetry)`; the no-argument plugin (the one the plugin directory loads) uses `GlobalOpenTelemetry`, so the OpenTelemetry Java agent or a globally registered SDK picks it up; without an SDK the spans are no-ops. Only the API is a dependency. |
| `jllm-micrometer` (`micrometer`) | Timers `jllm.llm.duration` (`agent`, `outcome`) and `jllm.tool.duration` (`tool`, `outcome`); counters `jllm.llm.tokens` (`agent`, `type`: input, output, cache_read, cache_creation, reasoning), `jllm.llm.cost` (`agent`, USD estimate), `jllm.llm.unpriced` (`agent`), `jllm.llm.errors`, `jllm.tool.errors`, `jllm.agent.runs` (`agent`, `outcome`), `jllm.agent.errors`. `new MicrometerPlugin(meterRegistry)`; the no-argument plugin records into `Metrics.globalRegistry`. |

A tool call carries no agent name, so a tool span or trace line is attributed to the innermost agent open in the chat:
exact for one running agent, approximate while several sub-agents of one chat run in parallel.

In a Spring Boot application add the starter instead of the plugin jar (the application's `OpenTelemetry` / `MeterRegistry`
bean is used): [jllm-otel-spring-starter](../../libs/frameworks/jllm-otel-spring-starter/README.md),
[jllm-micrometer-spring-starter](../../libs/frameworks/jllm-micrometer-spring-starter/README.md). A starter is a `HarnessPlugin` bean,
which `jllm-web-spring-starter` installs; use the starter or the plugin jar for an id, not both.

Writing your own adapter is the same few lines (the plugins above are the worked examples):

```java
public final class MyTracingPlugin implements HarnessPlugin {
    public String id() { return "my-tracing"; }

    public void install(PluginRegistrar r) {
        r.hook(HookEvent.POST_LLM, c -> {
            record("llm", c.agent(), c.durationMs(), c.usage(), c.isError());
            return HookResult.allow();
        });
        r.hook(HookEvent.POST_TOOL, c -> {
            record("tool " + c.tool(), null, c.durationMs(), null, c.isError());
            return HookResult.allow();
        });
    }
}
```

The factories `HookContext.afterLlm(...)` and `HookContext.postTool(..., durationMs)` carry the timing; the older
factories report `durationMs` 0. A hook that throws is logged and skipped.

## 3. Plugins and slash commands

A plugin bundles tools, hooks and commands. [How to create a plugin](plugins.md) builds one step by step, with settings,
user connections, endpoints and a screen.

```java
public final class DeployPlugin implements HarnessPlugin {
    @Override
    public void install(PluginRegistrar r) {
        r.tool(new SimpleTool("deploy_status", "Status of the last deployment", SimpleTool.schema(),
                        "Deploy", ToolKind.READ_ONLY, (ctx, in) -> deployer.status()))
         .hook(HookEvent.STOP, ctx -> { notifier.done(ctx.chatId()); return HookResult.allow(); })
         .command("/deploy", "Deploy the current branch", (chatId, arg, history) -> deployer.deploy(arg));
    }

    @Override
    public String id() { return "deploy"; }

    @Override
    public PluginDescriptor describe() { return PluginDescriptor.of("Deploys the current branch."); }
}

AgentHarness h = new AgentHarnessBuilder().modelClient(client).plugin(new DeployPlugin()).build();
```

A plugin can also register a `DocumentReader` for `read_file` (`r.documentReader(reader)`; see
[TOOLS](tools.md#document-readers)). Plugins listed in `META-INF/services/org.kendar.llm.harness.plugin.HarnessPlugin`
are found by `builder.discoverPlugins()`.

A plugin that needs the agent loop for a task (the flow engine does) looks up the host's `AgentRuns` service:

```java
AgentRuns runs = r.services().lookup(AgentRuns.class).orElseThrow();
RunResult res = runs.execute(new RunRequest(user, "reviewer", null, "Review the diff", null, null,
        RunRequest.Approvals.COLLECT, "my-plugin: review", null, Duration.ofMinutes(10), null));
if (res.status() == RunStatus.DENIED) askTheUser(res.approvalsNeeded());   // then run again with them in `approved`
```

The run goes through the same loop, role, permissions and `CallerScope` as a chat turn of `user`; the timeout is
required, cancels sub-agents and scripts, and ends the run as `TIMEOUT`. `runs.classify(user, system, question)` is one
short answer from the cheap model. See [embedding](../getting-started/embed-in-java.md#run-one-task-and-wait) for the
statuses.

`HarnessPlugin` and `WebPlugin` extend `JllmPlugin`. Every plugin has an id, returned by `id()` (pattern
`[a-z][a-z0-9-]{1,31}`, unique), and describes itself with `describe()`, a `PluginDescriptor`:

| `PluginDescriptor` | Use |
|---|---|
| `description` | shown in Admin > Plugins and in the setup wizard |
| `settings` | `SettingField`s: the host draws the form, checks and stores the values, globally, per role and per user |
| `connections` | `UserConnection`s: OAuth logins and pasted tokens the host keeps per user |
| `menu` | `PluginMenu`: entries in the main menu of the web application, each opening a Vue component of the jar in the main view ([how](plugins.md#7-a-screen-in-the-main-menu)) |

`install(registrar, settings)` receives the global values, `plugins.<id>.settings` (an empty object when absent); a plugin
overrides whichever `install` it needs. `registrar.pluginSettings().effective(ctx)` gives the values in force for the user
of a call, `registrar.connections().headers(ctx, name)` their credentials. Plugins passed with `builder.plugin(...)` are installed at `build()` and need no settings
entry (an entry with `"enabled": false` skips them). Plugins found by discovery, on the classpath or in
`builder.pluginDir(dir)` (jars, loaded by a child class loader with their own libraries inside), load only when listed
and enabled.
A plugin directory may hold a `.jarignore` file: one jar name without version per line (`jllm-foo` for
`jllm-foo-2.3.1.jar`; the full file name also works), `#` comments and blank lines allowed, case-sensitive. A listed jar
is skipped before it is opened, so none of its code runs:

```json
"plugins": {
  "pdf":  { "enabled": true },
  "docs": { "enabled": false },
  "js":   { "enabled": true, "settings": { "maxInnerCalls": 100 } }
}
```

A found plugin that is not listed, or has no `enabled`, is skipped with a WARN; a listed plugin that is not found gets a
WARN; a disabled one gets an INFO line. One INFO line summarises what loaded. Settings files merge per plugin id.
Installing a plugin means trusting it completely: its jar runs with the full rights of the server, and its screens run with
the session of the signed-in user. Do not let untrusted users write in the plugin directory.

Commands must start with `/`, contain no spaces and not clash with a built-in. They run without the model; the
returned string is shown to the user; an exception is shown as `error: …`. They appear in `/help`.

## 4. Approval policy

`ToolApprovalPolicy` decides what asks in `default` mode (and for non-`FILE_EDIT` tools in `plan`/`edit`):

```java
ToolApprovalPolicy policy = new ToolApprovalPolicy() {
    @Override public boolean requiresApproval(HarnessTool t) {
        return t.kind() != ToolKind.READ_ONLY && !t.name().startsWith("pets__");   // trust one API
    }
    @Override public void registered(HarnessTool t) { log.info("tool {}", t.name()); } // every tool, also MCP/REST
};
builder.approvalPolicy(policy);
```

The mode layer (`PermissionGate`) runs before it: `auto` allows everything, `edit`/`plan` allow `FILE_EDIT`. To
block a tool outright use a `PRE_TOOL` hook or `/tools disable`. Grants from `a` answers and the `auto` classifier
are applied after the policy.

## 5. Model providers

```java
public interface ModelClient {
    ModelResponse complete(ModelRequest request);
    default ModelResponse complete(ModelRequest request, CancelToken cancel) { return complete(request); }
    /** chatId may be null (no chat); the fake provider keys its per-chat state on it */
    String simpleComplete(String chatId, String system, String user, int maxTokens);
    default String simpleComplete(String chatId, String system, String user, int maxTokens, Consumer<Usage> usageSink) { … }
    /** explicit sampling temperature for yes/no decisions; a client that cannot send one (Anthropic) ignores it */
    default String simpleComplete(String chatId, String system, String user, int maxTokens, Double temperature,
                                  Consumer<Usage> usageSink) { … }
}
```

Built-in: `ModelClients.anthropic(AnthropicSettings, mapper)`, `ModelClients.from(LlmSettings, mapper)` (any
OpenAI-compatible endpoint, or `anthropic` by name), `ModelClients.ollama(model, mapper)`.

A new provider must:

- read `request.messages()` in **Anthropic shape** (`role`, `content` blocks `text`, `tool_use`, `tool_result`,
  `thinking`) and translate them;
- send `pinnedSystem` then `extraSystem` as system text, tools in the given order (cache prefix, see
  [CACHES](../reference/caches.md));
- return `ModelResponse(content, stopReason, usage)` with content in Anthropic shape (`text`, `tool_use` with `id`,
  `name`, `input`) and stop reasons `end_turn`, `tool_use`, `max_tokens`, `stop_sequence`, `pause_turn`, `refusal`;
- report `Usage(input, output, cacheRead, cacheCreation)` (input **excluding** cached tokens);
- throw `ModelException` on failure; a message matching `ModelException.isContextOverflow` ("too long", "context
  length", "413", …) triggers the strategy's overflow handling;
- honor `CancelToken` (`cancel.send(http, request)`, `cancel.sleep(ms)`) and throw `ModelCancelledException`.

Named providers, `/model` switching and temperature are described in [USAGE](../reference/usage.md#providers-and-temperature). A
`ModelRequest.chatId()` is the chat the call is for (null when none); `ModelRequest.temperature()` of `null` means "do not send"; wrap a client in `TemperatureModelClient` to give it a
default.

**Fallback.** `ProviderSettings.order` chains configured providers: `ProviderCatalog.client(...)` returns a
`FallbackModelClient` that tries them in ascending `order` when one throws a `ModelException` (not a context overflow,
not a cancellation). `FallbackModelClient.onFallback(listener)` reports the provider about to be tried. Retry stays
inside each client (`maxRetries`).

`fastModelClient(...)` (or the settings provider marked `"fast": true`) adds a small model for tool-group selection,
compaction summaries and the `auto` classifier. Unless `maxParallel` is -1 the main model is wrapped in
`LimitedModelClient(…, maxParallel)`. `ProviderCatalog` builds every provider with the credential resolver
(`OAuthSources.resolver()`): a provider with `userAuth` resolves the credential of the user of each call, read from
`CallerScope` once per `complete`, `stream` and `simpleComplete`. Without `modelClient(...)`, `activeProvider(name)` (or
the settings `defaultProvider`) selects the main provider, and `sessionProvider(...)` adds a session-only entry.

## 6. Sub-agent types

Configured in the settings `agents` list (or `HarnessSettings` built in code). The `task` tool offers them next to the
built-ins.

```json
"agents": [
  {"name": "reviewer", "description": "Reviews a diff for bugs",
   "tools": ["read_file", "grep", "glob", "bash"], "readOnly": false,
   "promptFile": "agents/reviewer.md", "inheritContext": true,
   "provider": "claude-haiku"}
]
```

| Field | Default | Meaning |
|---|---|---|
| `name` | required | `subagent_type`; must not clash with `general`, `explore`, `plan` |
| `description` | `""` | shown in the `task` description |
| `tools` | all | tool names it may get (still filtered by the selector) |
| `readOnly` | `false` | always PLAN mode with READ_ONLY tools |
| `prompt` / `promptFile` | none | added to its system text |
| `inheritContext` | `false` | start from a copy of the caller's conversation |
| `provider` | none | name of a provider from the settings list; authenticates the user of the call under that provider's rules |
| `temperature` | provider's | sampling temperature, 0 to 2 |
| `thinking` | provider's | reasoning effort: minimal, low, medium, high |

```mermaid
sequenceDiagram
    participant M as main agent
    participant T as task tool
    participant S as runSubAgent
    participant U as user
    M->>T: {subagent_type, prompts (max 8)}
    alt parallel allowed (maxParallel != 1, and read-only type or mode default/plan)
        T->>S: all prompts concurrently
    else
        T->>S: one after the other (global lock)
    end
    S->>S: messages = [parent copy if inheritContext] + prompt
    S->>S: mode = PLAN if readOnly else caller's mode
    S->>S: own tools (no task, no request_tool_group), own scratch dir
    loop own ReAct loop
        S-->>U: approval_request "[reviewer #3] bash" via parent sink
    end
    S->>S: transcript to SubAgentRunLog, usage billed to the chat
    T-->>M: [{prompt, runId, status ok|timeout|cancelled|failed|partial|stuck|refused|unverified, result}]
    Note over T,S: a sub-agent over execution.subAgentTimeoutSeconds, or still running at<br/>subAgentBatchTimeoutSeconds, is cancelled and reported timeout
```

Sub-agents inherit the caller's hooks, permission policy and chat grants; their transcript stays out of the chat log.

## 7. Context strategy

```java
public interface ContextStrategy {
    ContextStrategyKind kind();                 // CUSTOM for your own
    ContextView prepare(ContextTurn turn);      // every turn: messages to send
    ContextView onOverflow(ContextTurn turn);   // provider said too long; null = give up
    CompactResult compactNow(ContextTurn turn, String focus);   // /compact
    long contextTokens(String chatId, String agentKey, ArrayNode log);
    default ArrayNode inheritedView(String chatId, String agentKey, ArrayNode log) { return log; }
    default List<HarnessTool> tools() { return List.of(); }   // offered to every agent, same list each call
    default void install(Hooks hooks) { }
    default void release(String chatId, String agentKey) { }  // sub-agent finished
    default void forget(String chatId) { }
}
```

```java
builder.contextStrategy(deps -> new MyStrategy(deps.config(), deps.mapper()));   // MyStrategy: your ContextStrategy
```

`deps` gives `config`, `model`, `summaryModel` (fast or main), `approvals`, `mapper`, `metrics`, `subAgentRuns`.
Built-in kinds are `COMPACTION`, `MNEMONIC` and `SCOPE` (`context.scope.*`, `builder.scopeOptions(...)`); the todo
tools of `SCOPE` come from `tools()`, a pattern to reuse for a strategy that needs tools of its own. They are built by
`org.kendar.llm.harness.todo.TodoTools`, which the harness also offers with any strategy unless `context.todos` is false.

Contract:

- `ContextView(messages, changed, logChanged)`: return the log itself or a rendered copy. Set `logChanged` only if you
  rewrote `turn.log()` in place (the loop saves it). Set `changed` when the request differs from the previous one by
  more than appended messages (the last measured usage is then discarded).
- Never separate a `tool_use` from its `tool_result`; keep the first message a user message.
- `turn.prefix()` lets your own model calls reuse the cached prefix; `turn.usageSink()` bills them to the chat;
  `turn.main()` is false for sub-agents (do not ask the user then).
- One instance serves every chat and agent: key state by `(chatId, agentKey)` and synchronize.

## 8. Persistence

| Port | Default | CLI | Holds |
|---|---|---|---|
| `ChatSessionStore` | `InMemoryChatSessionStore` | `FileChatSessionStore` | `ChatSessionData`: messages (JSON lines), mode, tool groups, usage, title, agent id, message count |
| `SubAgentRunLog` | `InMemorySubAgentRunLog` | `FileHistorySubAgentRunLog` | sub-agent prompt, transcript, answer, status, usage |
| `MnemonicStore` | `InMemoryMnemonicStore` | `FileMnemonicStore` | mnemonic decisions per chat and agent |
| `StateStore` | `InMemoryStateStore` | `FileStateStore` | small JSON documents per chat: tool grants (`grants`), todo lists (`todos-<agent>`); `<history>/<chat>/state/<name>.json` |

```java
public interface ChatSessionStore {
    ChatSessionData save(ChatSessionData session);     // insert or replace by chatId
    Optional<ChatSessionData> find(String chatId);
    List<ChatSessionData> list(ChatVisibility visibility); // admitted chats, most recently updated first; filter in the store
    void delete(String chatId);
}
```

`save` is called after the user message, after every model response and after every tool-result message: make it
cheap or write behind. The `FileHistory*` stores are decorators: they wrap another store and mirror to
`<root>/<chatId>/<agentId>/messages.jsonl`, so a database store can be wrapped the same way.

### Spend ledger

`org.kendar.llm.harness.identity.SpendingManager` (jllm-harness) keeps the estimated cost per user and period key (day,
week, month, `total`, UTC) and admits turns against a limit: `begin(userId, limitPeriodKey, limitUsd, provisionalUsd)`
atomically admits while the spend, provisional amounts included, is below the limit (one turn more is allowed) and
reserves the provisional amount in every key; `settle` replaces it with the real cost, `release` removes it, `add` records
a cost outside a turn; `get`, `list`, `reset`, `deleteUser` read and clear. `RoleBudgetGuard` (web-commons) is the
`BudgetGuard` on top of it. Shipped: `FileSpendingManager` (`webauth/spend/<id>.json`, one process, one lock) and
`SqlSpendingManager` (table `user_spend`; one transaction with a conditional `UPDATE ... WHERE cost_usd < ?`, so several
nodes agree). The period keys come from the clock of the node that records the cost: with several nodes, a turn that
ends within the clock skew of two nodes around midnight UTC (or a week or month boundary) may be counted in the period
on either side of it. The tolerated skew is that of NTP-synchronised hosts (well under a second); the limit of the
period still holds, only the boundary is that fuzzy. The sandbox leases do not depend on it: they use the database
time. A reservation left by a crash stays counted until the spend is reset or the period ends, also when another node
takes the run over: the interrupted turn is never settled, the taking node reserves its own turns. Another store
supplies its own `SpendingManager` bean; `begin` must stay atomic across the callers it serves.

### Token stores

OAuth tokens (REST APIs, MCP servers, provider logins) go through `org.kendar.llm.harness.auth.TokenStore`. Shipped:
`FileTokenStore` (one file per principal, optional `TokenCipher` encryption, cross-process file lock) and
`NativeTokenStore` (macOS Keychain, Windows DPAPI, Linux Secret Service; single user). `AgentHarnessBuilder.tokenStore(store)`
takes any implementation and wins over the `tokenStore` settings ([MCP](mcp.md#6-token-storage)).

```java
public interface TokenStore {
    Optional<OAuthToken> get(String principalId, String name);   // principalId null: single user / shared login
    void put(String principalId, String name, OAuthToken token);
    boolean remove(String principalId, String name);
    List<String> names(String principalId);
    default void removeAll(String principalId) { ... }           // user deleted
    default boolean compareAndPut(String principalId, String name, OAuthToken expected, OAuthToken next) { ... }
    default <T> T locked(String principalId, String name, Supplier<T> action) { ... } // in-process by default
    default boolean crossProcess() { return false; }
    String describe();                                             // "file ...", "macOS keychain": never a secret
}
```

Rules:
- Only keep tokens. Never refresh them in the store: the harness refreshes under `locked`, re-reads, and saves with
  `compareAndPut`; a second refresher of a rotating refresh token would break the first.
- `compareAndPut` with `next == null` removes the entry (a revoked token).
- Implement `locked` and `crossProcess()` when several processes share the store, else the refresh is safe inside one
  process only.
- Never log `OAuthToken` contents (its `toString` hides them).

Example: HashiCorp Vault KV v2, where `compareAndPut` maps to Vault's `cas` (check-and-set), so it is safe across
processes. `vault` is your client of choice; none is a harness dependency.

```java
final class VaultTokenStore implements TokenStore {
    private final VaultKv vault;                        // your KV v2 client: read(path) -> {data, version}, write(path, data, cas)

    private static String path(String p, String name) {
        return "jllm/" + (p == null ? "-" : p) + "/" + URLEncoder.encode(name, UTF_8);
    }

    public Optional<OAuthToken> get(String p, String name) {
        return vault.read(path(p, name)).map(v -> Tokens.fromJson(v.data()));
    }

    public void put(String p, String name, OAuthToken t) {
        vault.write(path(p, name), Tokens.toJson(t), null);           // unconditional
    }

    public boolean compareAndPut(String p, String name, OAuthToken expected, OAuthToken next) {
        var cur = vault.read(path(p, name));
        if (!Objects.equals(cur.map(v -> Tokens.fromJson(v.data())).orElse(null), expected)) return false;
        int cas = cur.map(VaultKv.Entry::version).orElse(0);      // 0: create only
        try {
            if (next == null) vault.delete(path(p, name));
            else vault.write(path(p, name), Tokens.toJson(next), cas);
            return true;
        } catch (VaultKv.CasMismatch e) {
            return false;                                          // another process won: the harness uses its token
        }
    }

    public <T> T locked(String p, String name, Supplier<T> action) { return action.get(); } // CAS does the work
    public boolean crossProcess() { return true; }
    public boolean remove(String p, String name) { return vault.delete(path(p, name)); }
    public List<String> names(String p) { return vault.list("jllm/" + (p == null ? "-" : p)); }
    public String describe() { return "vault " + vault.address(); }
}
```

Other choices:
- **A database table** `(principal, name, data, version)` with the data encrypted by `TokenCipher`
  (`cipher.encrypt(json)` / `decrypt(sealed)`); `compareAndPut` is an `UPDATE ... WHERE version = ?`.
- **AWS Secrets Manager** works too, but each refresh is a paid, rate-limited write per user and hour; a database
  scales better.

## 9. Sandbox

A sandbox is a `Layout` (where a chat works on the host) plus a runner (how commands run). `SandboxExecutor` is the
runner seen by the harness; it extends four narrow interfaces:

```java
public interface Layout {                     // host directories
    Path location();
    Path workDir(String chatId);              // root of the file tools' jail
    Path scratchDir(String chatId, String agentId);
    default boolean sharedWorkDir();
    default Path chatStorage(String chatId);
    void deleteWorkDir(String chatId);
}
public interface Exec {                       // commands
    ExecutionResult execute(String chatId, String command, Duration timeout);
    default ExecutionResult execute(String chatId, Path runDir, Path readOnlyDir, String command, Duration timeout);
    ExecutionResult execute(String chatId, Path scratchDir, boolean planMode, String command, Duration timeout);
    default String shellDescription();        // appended to the bash tool description (shell syntax)
    default String displayPath(Path p);       // how the model and the user see a path
    // environmentWhitelist, outputLogLimit, shell
}
public interface SandboxFiles {
    default FileBackend files(String chatId, String agentId);  // null: the file tools use workDir on the host
}
public interface Lifecycle {
    // allowLocalFallback, localFallbackActive, backup, clean (resources outside the work dir), close
}
public interface SandboxExecutor extends Layout, Exec, SandboxFiles, Lifecycle { }
```

| Layout | Work dir |
|---|---|
| `DirLayout` (default) | `<sandbox.tempDir>/<chatId>` |
| `CwdLayout` (CLI) | the project directory for every chat |
| `ChatDirLayout` (web) | `<base>/<chatId>`, with its own `.jllm` |

| Runner | Isolation |
|---|---|
| `LocalSandboxExecutor(layout)` (default: `LocalSandboxExecutor.of(config)`; settings `sandbox.backend: local`) | none: plain processes as the JVM user, for trusted single-user use only; plan mode is advisory |
| `RemoteExecSandboxExecutor` (settings `sandbox.backend: docker`) | a long-running container with an HTTP daemon, `standard` or `hardened` profile, `chat` or `user` scope, per-container token; the only isolated runner |

Do not call the constructors for the container runner: `new SandboxFactory().runner(new ProcessDockerCommandRunner())
.create(settings, config, layout, Kind.CLI | Kind.WEB)` is the single place that turns settings into a runner (CLI and web
both use it). It also takes `userOf` (chat id to user id, `user` scope), `policy` (a `SandboxPolicy`: per user and per
chat profile, scope, limits, network, clean-up policy and `DockerHostSpec`, the docker host with its own truststore), `backupStore` (`BackupRecordStore`), `snapshots` (`Snapshots`: the `WorkspaceSnapshotStore` of `libs/core/jllm-snapshot`, its policy and the step links; default a `LocalSnapshotStore` on `<layout>/.snapshots`) and `onWarning`. The container runner also offers `migrateScope(userId, chatIds, from, to)` (a scope change: stop the commands, back up, rewrite the workspace into the new layout, drop the old containers; failures keep the backup) and `backupInfo` / `openBackup(ownerKey)` (the newest snapshot, as a temporary zip) for a download; the web wraps them in `SandboxBackend` and decides who may call them. The per-command docker runner
and `docker.mode` are removed.

Docker settings come from `HarnessConfig.Docker` (`binary`, `image` default `python:3.12-slim@sha256:...` (`DEFAULT_IMAGE`; on the web a role's allowed image goes in `SandboxPolicy.image`), `profile`, `scope`,
`memory`, `cpus`, `pidsLimit`, `user`, `network`, clean-up policy: `idleMinutes`, `action`, `retentionDays`, `maxWorkspaceBytes`, `maxImageBytes`, `keepImages`), set in the settings file under `sandbox.docker`. With
the local runner the file tools run in the JVM against `workDir` and only `bash` goes through the executor; `files(chatId,
agentId)` returns a `FileBackend` for the container runner: then all file tools go through it and no host paths are used.
To plug in another remote sandbox, implement `FileBackend` (read, write, stat, glob, grep and the browse calls) and return
it from `files`. `run_js` is not a runner: it is always present next to the runner and may use the container as its
storage. Full description: [SANDBOX](sandbox.md).

## 10. Metrics and pricing

```java
builder.metrics(new HarnessMetrics() {
    public void modelCall(String user, Duration d, String outcome) { … }   // ok, error, cancelled; user may be null
    public void tokens(String user, Usage u) { … }
    public void toolCall(String tool, String outcome, Duration d) { … }
    public void turn() { … }
    public void compaction(int tier) { … }
    public void context(String kind) { … }                       // mnemonic: mask, segment
    public void approval(String kind, boolean approved) { … }    // tool, context
});
```

Prices are not set on the builder: each provider carries an optional `ModelPricing` (`providers[].pricing` of the settings, LiteLLM keys, USD per token) and a turn is priced with the provider that answered ([Observability](../enterprise/observability.md#cost-control)).

## 11. Prompts

All built-in prompts are classpath resources under `/agent-harness/prompts/`, loaded by `Prompts.load`. Lines
starting with `# ` are comments and are dropped.

| File | Used for |
|---|---|
| `system-prompt.md` | base system prompt of every agent |
| `subagent-suffix.md`, `subagent-readonly-suffix.md` | added for sub-agents |
| `agent-explore.md`, `agent-plan.md` | built-in agent types |
| `compaction-*.md` | summary instructions, rules and template |
| `mnemonic-suffix.md`, `mnemonic-handoff.md` | mnemonic strategy |
| `tool-selector-system.md` | tool-group selection |
| `tool-classifier-system.md` | `auto`-mode classifier |

Project rules go in `builder.systemPrompt(...)` or instruction files. To replace a built-in prompt, put a resource
with the same path earlier on the class path.

## 12. Testing

`HarnessTestSupport` (`org.kendar.llm.harness.testsupport`) ships in `jllm-test-support` (scope `test`):

| Helper | Use |
|---|---|
| `ScriptedModel` | fake `ModelClient`: `enqueue(...)` responses, `simpleReplies` for `simpleComplete`, or a `handler`; records every request in `requests` |
| `text`, `json` | build a text response, parse JSON written with single quotes |
| `tool(name, group, kind, body)`, `config(baseDir)` | quick tool and test config |

`Rig` (a wired `AgentLoop` over a `ScriptedModel`), `Events`, `CountingMetrics`, `toolUse` and `resp` are not part of this
module: they live in the harness's own test sources (`libs/core/jllm-harness/src/test/.../HarnessTestSupport.java`).

```java
ScriptedModel model = new ScriptedModel().enqueue(text("one row"));
// pass `model` to AgentHarnessBuilder.modelClient(...) and run a chat; model.requests records every request
```

## 13. Web storage

A web application built on `jllm-web-spring-starter` keeps its users, roles, skills, sign-in sessions, settings and tokens
behind interfaces. `jllm-web` ships file and in-memory implementations (`FileStoresAutoConfiguration`, used when no other bean of the
type exists); `jllm-sql-spring-starter` ships SQL ones ([README](../../libs/frameworks/jllm-sql-spring-starter/README.md): SQLite,
MySQL, PostgreSQL by JDBC url, plain JDBC). `jllm.store` is `file` or `sql` (anything else stops the start). The
controllers and the harness depend only on the interfaces.

```mermaid
flowchart LR
    subgraph WC["jllm-harness: org.kendar.llm.harness.identity"]
        UR["UserRepository / User"]
        RR["RoleRepository / Role"]
        SR["SkillRepository"]
        LS["LoginSessionRepository"]
    end
    subgraph HC["jllm-harness: optional beans read by the starter (HarnessFactory, jllm-web-commons)"]
        SS["SettingsSource"]
        SK["SettingsSink"]
        HI["HarnessIdentity.tokenStore()"]
    end
    subgraph WEB["jllm-web (jllm.store=file)"]
        FUR["FileUserRepository"]
        FRR["FileRoleRepository"]
        FSR["FileSkillRepository"]
        ILR["InMemoryLoginSessionRepository"]
    end
    FUR --> UR
    FRR --> RR
    FSR --> SR
    ILR --> LS
```

| Interface | Module, package | Default (jllm-web) | Holds |
|---|---|---|---|
| `UserRepository` | jllm-harness, `...harness.identity` | `FileUserRepository`: `webauth/users/<id>.json` | `User`: id, name, role, email, external id, password hash, per-source credential headers (`env:NAME` only), disabled tools and skills |
| `RoleRepository` | jllm-harness, `...harness.identity` | `FileRoleRepository`: `webauth/permissions/<role>.json` | `Role`: tool patterns, read-only, approval `ask`/`off`, tool permissions, settings (free JSON per feature, `sandbox` one of them); the fixed `admin` role may be stored (SQL: seeded row) and is never deleted |
| `SkillRepository` | jllm-harness, `...harness.identity` | `FileSkillRepository`: `webauth/global-skills/`, `webauth/user-skills/<id>/` | global and per-user skills (name, description, content) |
| `LoginSessionRepository` | jllm-harness, `...harness.identity` | `InMemoryLoginSessionRepository` (a restart signs everybody out) | cookie token → user id, sliding `TTL` of 7 days |
| `ConfigProvider` | jllm-harness, `...harness.settings` | web: `SqlConfigProvider` (SQL store) or `RemoteFileConfigProvider` (`jllm.store=file`, JSON files under `jllm.config-dir`); CLI: `FileConfigProvider` (folder-trust gated) | where a harness gets its settings layers, instructions (`InstructionRepository`), agents (`AgentRepository`, inline prompts), skills and plugin storage. The web host accepts only a `VirtualConfigProvider` (SQL or server-only files) and refuses settings that name files (`promptFile`, skill `path`, `instructionFiles`) |
| `SettingsSource` | jllm-harness, `...harness.settings` | CLI: `FileSettingsSource`: `~/.jllm/settings.json`, `<project>/.jllm/settings.json`, `--settings`. Web: the provider's | `SettingsLayer`s, `GLOBAL` → `PROJECT` → `EXPLICIT` (→ `STORED`), a later layer wins |
| `SettingsSink` | jllm-harness, `...harness.settings` | `FileSettingsSink`: `webauth/stored-settings.json` (SQL: `SqlSettingsSink`, table `settings_section`) | the settings an admin edits at runtime, one JSON value per top-level section; joined last as the `STORED` layer, so a stored value wins; secrets as `env:NAME` only |
| `FolderTrust` | jllm-harness, `...harness.settings` | `FileFolderTrust.user()`: `~/.jllm/trusted.json` (CLI only; the web host has no project folder) | trust of project folders (SHA-256 of `.jllm/`, approved loosenings) and of single project MCP servers/hooks, tied to a SHA-256 of the definition |
| `TokenStore` | jllm-commons, `...harness.auth` | `FileTokenStore` from the `tokenStore` settings | OAuth tokens per principal ([8](#token-stores)) |
| `ChatSessionStore`, `SubAgentRunLog`, `StateStore` | jllm-commons, `...harness.session`, `...harness.state` | `FileChatSessionStore`, `FileHistorySubAgentRunLog`, `FileStateStore` under `<base>/<chatId>/.jllm/history` | chats, sub-agent runs, per-chat state ([8](#8-persistence)) |
| `MnemonicStore` | jllm-harness, `...harness.context.mnemonic` | `FileMnemonicStore` under the same root | mnemonic decisions per chat and agent |

```java
public interface UserRepository {
    Optional<User> find(String id);
    List<User> all();
    boolean exists(String id);
    User create(String id, String name, String role, String passwordHash, String email); // IllegalStateException if it exists
    User createExternal(String id, String name, String role, String email, String externalId);
    Optional<User> findByExternal(String issuer, String sub);
    List<User> findByEmail(String email);
    User setExternalId(String id, String externalId);
    User setEmail(String id, String email);
    User setName(String id, String name);                                   // setters: NoSuchElementException if unknown
    User setRole(String id, String role);
    User setPassword(String id, String passwordHash);                       // null = default password
    User setCredentials(String id, Map<String, Map<String, String>> credentials);
    User setDisabledTools(String id, List<String> patterns);
    User setDisabledSkills(String id, List<String> names);
    boolean delete(String id);
}

public interface RoleRepository {
    Optional<Role> find(String name);
    List<Role> all();
    void save(Role role);
    boolean delete(String name);
}

public interface SkillRepository {
    List<Skill> global();
    List<Skill> own(String userId);
    Optional<Skill> findGlobal(String name);
    Optional<Skill> findOwn(String userId, String name);
    Skill writeGlobal(String name, String description, String content);
    Skill writeOwn(String userId, String name, String description, String content);
    boolean deleteGlobal(String name);
    boolean deleteOwn(String userId, String name);
    void deleteAllOwn(String userId);
    List<String> ownersOf(String name);
}

public interface LoginSessionRepository {
    Duration TTL = Duration.ofDays(7);
    String create(String userId, Instant notAfter); // token: at least 256 random bits; notAfter null = no hard end
    Optional<String> find(String token);       // slides the expiry, never past notAfter
    void revoke(String token);
    void revokeUser(String userId, String keep);
}

@FunctionalInterface
public interface SettingsSource {
    List<SettingsLayer> layers();              // global, project, explicit; a missing layer is left out
}

public interface SettingsSink {               // base class AbstractSettingsSink: snapshot, checks, listeners
    Optional<JsonNode> get(String section);    // from an in-memory snapshot, a copy
    Map<String, JsonNode> sections();
    void put(String section, JsonNode value);  // replaces the section, atomically; then swaps the snapshot
    boolean remove(String section);
    void reload();                             // read the store again (another node, a hand edit)
    void onChange(Consumer<Map<String, JsonNode>> listener);
    SettingsSource over(SettingsSource base);  // base layers, then STORED
}
```

Wiring:
- `UserRepository`, `RoleRepository`, `SkillRepository`, `LoginSessionRepository`: beans. The `jllm-web` ones are
  `@ConditionalOnMissingBean` in `FileStoresAutoConfiguration`, ordered after `JllmSqlAutoConfiguration`: supply your
  own beans (or the SQL starter) and they win.
- `SettingsSource`, `SettingsSink`: optional beans read by the starter's `JllmWebAutoConfiguration`
  (`ObjectProvider`); without them the files are used (no sink: no stored layer). `jllm-web` supplies a
  `FileSettingsSink` when no other `SettingsSink` bean exists; the SQL starter supplies `SqlSettingsSink`.
- `TokenStore`: returned by your `HarnessIdentity.tokenStore()`; null = the store the `tokenStore` settings describe,
  under `HarnessIdentity.tokenDir()`.
- `HarnessIdentity`, `WebAuthentication`, `ChatAccess` (sign-in, per-user policy, chat ownership) are beans too;
  `JllmWebAutoConfiguration` falls back to "nobody signs in" without them.

Rules every store keeps (the helpers are static methods on the interfaces):
- ids and names `[a-z0-9_-]{1,64}` (`UserRepository.validId`, `SkillRepository.validName`);
- credential values only `env:NAME` references (`UserRepository.checkCredentials`), never secrets;
- skills at most 64 KB (`SkillRepository.checkSize`) and 50 own skills per user (`MAX_OWN`);
- read on each use: a change applies at once, no cache across requests;
- a persistent login session store keeps a hash of the token, never the token.

Chat history: `ChatSessionStore`, `SubAgentRunLog`, `MnemonicStore` and `StateStore` ([8](#8-persistence)) are
optional beans read by `JllmWebAutoConfiguration`; without them `HarnessFactory` uses `FileChatSessionStore`,
`FileHistorySubAgentRunLog`, `FileMnemonicStore` and `FileStateStore` under each chat's history root
(`<base>/<chatId>/.jllm/history`). Chat retention (`chatRetentionLimit`) picks the chats to delete from `ChatSessionService.list()` (all chats).
The web chat list asks the store only for what the user may see (`ChatAccess.visibility(user)` -> `ChatVisibility`: everything, owned, one owner, nothing); `canSee` stays the final check.

The SQL implementation is a worked example: [jllm-sql-spring-starter](../../libs/frameworks/jllm-sql-spring-starter/README.md) (tables, error
mapping, token table with optional encryption, per-dialect schema script).

## 14. Exceptions

Extend `org.kendar.llm.harness.error.HarnessException`, never `RuntimeException`. If the exception must keep a JDK
parent (`IOException`, `IllegalArgumentException`, `IllegalStateException`, checked `Exception`) because callers catch
it by that type, keep the parent and add `implements HarnessFailure`. A test in every module that ships jllm classes (`jllm-harness`, `jllm-web-commons`,
`jllm-web`, the plugins, the Spring starters, `jllm-cli`, ...) fails on a direct `RuntimeException` subclass or an unmarked direct `Exception`
subclass. Boundaries (run loop, tool dispatch, workflow steps, REST) show a failure's message only when it is a `HarnessFailure` (`HarnessFailure.publicMessage`); any other throwable is logged and shown as its type. A tool that refuses a call on purpose throws `ToolInputException` (bad argument or target state; an `IllegalArgumentException`) or `ToolRefusedException` (blocked address, failed download; an `IllegalStateException`), both in `org.kendar.llm.harness.error`, so the model sees the message and can correct the call. A health check that finds its dependency down throws `HealthApi.CheckFailed`; its message is shown to administrators in the detail. Use `IllegalArgumentException`/`IllegalStateException` for programming errors.
