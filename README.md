<div align="center">

# JLLM

**The self-hosted, governed agent platform for Java teams and the organizations they serve.**

Run AI agents that act on real systems (your code, MCP servers, REST APIs, files, shell) for many users at once,
under single sign-on, roles, human approval, Docker sandboxes and audit. Any model: Anthropic, Gemini, OpenAI,
Qwen, Grok, Ollama, llama.cpp, vLLM, plus a LiteLLM proxy with per-user keys and limits, and an offline [`fake` provider](docs/guides/fake-provider.md) for testing.

[![CI](https://github.com/kendarorg/jllm/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/kendarorg/jllm/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/kendarorg/jllm)](https://github.com/kendarorg/jllm/releases)
[![Maven Central](https://img.shields.io/maven-central/v/org.kendar.llm/jllm-harness)](https://central.sonatype.com/namespace/org.kendar.llm)
[![License](https://img.shields.io/badge/license-Apache--2.0-blue)](LICENSE)

[Quickstart](#quickstart) | [Docs](docs/index.md) | [Securing a deployment](docs/enterprise/securing-and-enterprise-setup.md) | [Flows](docs/guides/workflow.md) | [Embed in Java](docs/getting-started/embed-in-java.md) | [Why JLLM](docs/why-jllm.md)

<a href="docs/images/flows_web.png"><img src="docs/images/flows_web.png" alt="JLLM web platform: flow editor with plan, implement, review, gate, test and rework steps" width="720"></a>

</div>

JLLM is an agent runtime with three faces on one governed core. **`jllm-web`** is a multi-user server an organization
runs for its people: they sign in with the company identity provider, their role decides which tools the agent may
use and which calls need their approval, and each user's commands run in their own container. **`jllm-workflows`**
turns business processes into step graphs where the engine decides the path and the model works inside each step.
**`jllm-harness`** is the same runtime as a Java 21 library, to put an agent inside your own product. A terminal agent,
**`jllm-cli`**, completes the set.

| | |
|---|---|
| **Shared, not per desktop** | one server for the whole organization; chats, users, roles and settings in SQL (SQLite, MySQL, PostgreSQL) |
| **Single sign-on and roles** | OIDC sign-in, identity provider groups mapped to roles, per-role allow / ask / deny for every tool pattern ([identity](docs/enterprise/identity-and-access.md)) |
| **Human approval** | the agent asks before writes, commands or contacting a new host; the user answers in the chat ([security model](docs/enterprise/security-model.md)) |
| **Isolation** | a Docker sandbox per chat or per user, hardened profile, remote Docker hosts; path jail for files; a JavaScript sandbox with no host access ([sandbox](docs/guides/sandbox.md)) |
| **Deterministic flows** | visual flow editor; runs wait for human answers, survive restarts and resume without repeating steps ([flows](docs/guides/workflow.md)) |
| **Your systems as tools** | Java code, MCP servers, REST APIs from an OpenAPI URL with per-user OAuth ([MCP and REST](docs/guides/mcp.md), [tools](docs/guides/tools.md)) |
| **Audit and observability** | hooks on every call and admin change, OpenTelemetry spans, Micrometer metrics, JSONL run traces ([governance](docs/enterprise/governance-and-audit.md), [observability](docs/enterprise/observability.md)) |
| **Bring your own model** | Anthropic, Gemini, any OpenAI-compatible endpoint, local models; fallback chains ([provider auth](docs/guides/provider-auth.md)) |

> [!NOTE]
> JLLM is **not** a language model or an inference engine, and is unrelated to other projects named *jllm*
> (for example beehive-lab/jllm). It calls models over HTTP; those engines can serve as its backend. It is not a RAG
> toolkit either: use LangChain4j or Spring AI for retrieval and expose it as a tool
> ([JVM landscape](docs/comparisons/jvm-landscape.md)).

## Quickstart

Java 21. Set the key of your model provider first: `ANTHROPIC_API_KEY`, `OPENAI_API_KEY`, `GROK_API_KEY` or
`QWEN_API_KEY` (local models need none).

Download the zip from [Releases](https://github.com/kendarorg/jllm/releases) and unzip it, or build from source:

```sh
scripts/setup/setup.sh      # .ps1 / .cmd on Windows: GraalJS for the JavaScript sandbox, then the first build
```

See [CLI and web](docs/getting-started/cli-and-web.md) and [JS](docs/guides/js.md#enabling).

### Option 1: The web platform

```sh
./run-web.sh          # release zip; run-web.cmd on Windows; http://localhost:8080
scripts/run/run-web.sh    # from source; .ps1 / .cmd on Windows
```

This runs `webSafe`: loopback only, random passwords (the administrator's is logged once), every role in a Docker
sandbox without network, approval before writes and commands. Docker must be installed. The first argument, optional,
names another configuration. See [Configurations](docs/guides/configurations.md).

> `webSafe` is for testing on one trusted machine. Before serving other users or a network (OIDC, MySQL or PostgreSQL,
> encrypted token store, TLS proxy), follow
> [Securing a jllm-web deployment](docs/enterprise/securing-and-enterprise-setup.md), with
> [Hardened configuration](docs/enterprise/hardened-config.md), [Deployment](docs/enterprise/deployment.md) and the
> [threat model](docs/enterprise/threat-model-and-acceptance.md).

### Option 2: The terminal agent

```sh
./run-cli.sh          # release zip; run-cli.cmd on Windows
scripts/run/run-cli.sh    # from source; .ps1 / .cmd on Windows
```

This runs `cliSafe`: writes and commands ask first, commands run in Docker with no host fallback, `.env` writes and
`rm -rf` denied. The first argument, optional, names another configuration. See [jllm-cli](jllm-cli/README.md).

> `cliSafe` is for testing. Before using it on real projects, review the [security model](docs/enterprise/security-model.md),
> the [sandbox](docs/guides/sandbox.md) and the [cliSafe settings](docs/guides/configurations.md#clisafe); never pass
> `--trust-project` for a folder you have not read.

### Option 3: Embed the agent in your Java application

```xml
<dependency>
    <groupId>org.kendar.llm</groupId>
    <artifactId>jllm-harness</artifactId>
    <version>${jllm.version}</version>
</dependency>
```

```java
AgentHarness h = new AgentHarnessBuilder()
    .modelClient(ModelClients.anthropic(AnthropicSettings.defaults(System.getenv("ANTHROPIC_API_KEY")), mapper))
    .tools(List.of(myTool))                      // your Java code as tools
    .settings(Path.of("harness.json"))           // MCP servers and REST APIs
    .approvalPolicy(ToolApprovalPolicy.byKind()) // what runs without asking
    .systemPrompt("You work on the billing system. Never refund over 100 EUR without asking.")
    .build();

String chatId = h.sessions().create(null).chatId();
h.subscribe(chatId, 0, ev -> push(ev));          // text, tool_call, approval_request, ...
h.start(chatId, "Why was invoice 4711 charged twice?");
```

The core has no application framework (Jackson, the JDK `HttpClient` and a few small libraries); Spring Boot starters
are optional. See [Embed in Java](docs/getting-started/embed-in-java.md) and [Spring Boot](docs/getting-started/spring-boot.md).

> [!WARNING]
> The `unsafe` configuration (`run-web unsafe`, `run-cli unsafe`) gives the agent a local shell with full access to
> your machine and uses default passwords. Development only: never expose it on a network or use it on data you care
> about.

## Architecture

```mermaid
flowchart TB
    subgraph Front["Front ends"]
        direction LR
        WEB["jllm-web<br/>multi-user server<br/>OIDC SSO · roles · SQL"]
        WF["jllm-workflows<br/>flow engine + editor"]
        CLI["jllm-cli<br/>terminal agent"]
        APP["Your Java application<br/>embedded jllm-harness"]
        WEB ~~~ WF ~~~ CLI ~~~ APP
    end

    H["AgentHarness<br/>agent loop · sessions · events"]
    M["Model<br/>Anthropic · Gemini · OpenAI-compatible<br/>Ollama · llama.cpp · vLLM"]

    subgraph Gate["Every tool call"]
        direction LR
        G1["Schema check"] --> G2["Hooks<br/>deny · rewrite · audit"]
        G2 --> G3["Role permissions<br/>allow · ask · deny"]
        G3 --> G4["Human approval"]
        G4 --> G5["Sandbox<br/>Docker per chat/user<br/>path jail · JS sandbox"]
    end

    subgraph Tools["Tools"]
        direction LR
        T1["Your Java code"]
        T2["MCP servers"]
        T3["REST APIs<br/>OpenAPI · per-user OAuth"]
        T4["Files · shell · web"]
        T1 ~~~ T2 ~~~ T3 ~~~ T4
    end

    O["Audit · OpenTelemetry · Micrometer · traces"]

    Front --> H
    H <--> M
    H --> Gate
    Gate --> Tools
    Gate -.-> O
```

Every front end runs the same harness, so a rule set once (a role, a deny rule, a sandbox) holds in the web platform,
in flows, in the CLI and in your embedded agent. Stores, approvals, metrics and the sandbox are interfaces you can
replace. Module list and internals: [overview](docs/reference/overview.md), [extending](docs/guides/extending.md).

<table>
<tr>
<td align="center" width="33%"><a href="docs/images/chat_web.png"><img src="docs/images/chat_web.png" alt="Web chat with tool calls and a confirmation" width="240"></a><br>Tool calls, visible and confirmed</td>
<td align="center" width="33%"><a href="docs/images/tools_auth_web.png"><img src="docs/images/tools_auth_web.png" alt="Approval dialog before contacting a new host" width="240"></a><br>Approval before a new host</td>
<td align="center" width="33%"><a href="docs/images/roles_web.png"><img src="docs/images/roles_web.png" alt="Role editor: allow, ask or deny per tool pattern" width="240"></a><br>Roles: allow, ask, deny</td>
</tr>
</table>

## Quality

400+ test classes with [aggregated coverage](docs/coverage/README.md), CI with Docker sandbox isolation tests and
supply-chain checks, and an [evaluation history](eval/jllm-eval/eval-results/history/INDEX.md) against real models graded
by checks and an LLM judge. Known limits, stated plainly: one OIDC provider, one global API key per model provider,
no external security audit ([roadmap and limits](docs/enterprise/roadmap-and-limits.md)).

## More documentation

- [Docs index](docs/index.md)
- [Why JLLM](docs/why-jllm.md) and [comparisons](docs/comparisons/jvm-landscape.md)
- [Security model](docs/enterprise/security-model.md)
- [Contributing](CONTRIBUTING.md), [Security policy](SECURITY.md), [License: Apache 2.0](LICENSE)
