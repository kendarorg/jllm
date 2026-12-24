<div align="center">

# JLLM

**The enterprise agent runtime and platform for Java.**

Run AI agents that act on real systems (your code, MCP servers, REST APIs, files, shell) for many users at once,
under single sign-on, roles, human approval, Docker sandboxes, spend limits and audit. Any model: Anthropic, Gemini, OpenAI,
Qwen, Grok, Ollama, llama.cpp, vLLM, plus a LiteLLM proxy with per-user keys and limits, and an offline [`fake` provider](docs/guides/fake-provider.md) for testing.

[![CI](https://github.com/kendarorg/jllm/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/kendarorg/jllm/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/kendarorg/jllm)](https://github.com/kendarorg/jllm/releases)
[![Maven Central](https://img.shields.io/maven-central/v/org.kendar.llm/jllm-harness)](https://central.sonatype.com/namespace/org.kendar.llm)
[![License](https://img.shields.io/badge/license-Apache--2.0-blue)](LICENSE)

**[Quickstart](#quickstart)** | [Benchmark](#benchmark-86-on-swe-bench-verified-mini-with-a-small-model) | [Features](#features-by-capability) | [Comparison](#how-it-compares) | [Status](#status-implemented-experimental-planned) | [Docs](docs/index.md) | [Guided setup](docs/getting-started/setup-wizard.md) | [Securing a deployment](docs/enterprise/securing-and-enterprise-setup.md) | [Flows](docs/guides/workflow.md) | [Embed in Java](docs/getting-started/embed-in-java.md) | [Why JLLM](docs/why-jllm.md)

<a href="docs/images/flows_web.png"><img src="docs/images/flows_web.png" alt="JLLM web platform: flow editor with plan, implement, review, gate, test and rework steps" width="720"></a>

</div>

JLLM is an agent runtime and platform. An *agent runtime* is the loop (model call, tool calls, results, repeat) plus
control over what the agent may touch. A *platform* is what an organization needs around it: shared server, sign-in,
roles, approvals, isolation, cost limits and audit. It ships as a Java 21 library (`jllm-harness`), a multi-user server
(`jllm-web`), a workflow engine (`jllm-workflows`) and a terminal agent (`jllm-cli`), all on one governed core.

## Quickstart

You need Java 21 and Docker, plus Maven if you build from source. No API key is needed: the offline `fake` provider
echoes your input and makes real tool calls, so you see the approval gate before paying for a model.

**From the release zip:** download `jllm-<version>.zip` and `setup.sh` / `setup.ps1` from
[Releases](https://github.com/kendarorg/jllm/releases) into one folder.

| Linux / macOS | Windows (PowerShell) |
|---|---|
| `./setup.sh` | `.\setup.ps1` |
| `cd jllm-<version>` | `cd jllm-<version>` |
| `./run-cli.sh --provider fake` | `.\run-cli.cmd --provider fake` |

**From source:**

| Linux / macOS | Windows (PowerShell) |
|---|---|
| `git clone https://github.com/kendarorg/jllm && cd jllm` | `git clone https://github.com/kendarorg/jllm; cd jllm` |
| `dev/setup.sh` | `.\dev\setup.ps1` |
| `dev/run-cli.sh --provider fake` | `.\dev\run-cli.ps1 --provider fake` |

At the prompt, type `!list`, then `!use read_file`. For a real model, set `ANTHROPIC_API_KEY` (or `OPENAI_API_KEY`,
`GEMINI_API_KEY`, ...) and start without `--provider fake`. For the web app, use `run-web` instead of `run-cli` and open
http://localhost:8080.

**Full walkthrough, with the web app, real models and troubleshooting: [Quickstart](docs/getting-started/quickstart.md).**

## Benchmark: 86% on SWE-bench Verified mini with a small model

The JLLM agent with the small, cheap Claude Haiku 5.5 (high thinking) resolved **43 of 50** real GitHub issues (SWE-bench
Verified mini, scored by the official harness), ahead of opencode and mini-swe-agent on the same tasks and the same
model, with fewer tokens than both.

| Agent | Resolved | Tokens | Tokens per task | Avg task |
|---|---|---|---|---|
| **JLLM** | **43/50 (86%)** | **17.1M** | **341k** | **1m 35s** |
| opencode | 42/50 (84%) | 25.4M | 509k | not recorded |
| mini-swe-agent | 38/50 (76%) | 19.3M | 386k | 2m 09s |

One run each, so read the gaps as a hint, not a ranking.

Every run, with tokens and cost: [eval/index.md](eval/index.md).

## The problems it solves

| Problem | What JLLM does |
|---|---|
| Agent frameworks give you a loop, not controls: every team rebuilds permissions and approvals | one gate on every tool call: schema check, hooks, role allow / ask / deny, human approval, sandbox |
| Coding agents run on one developer's desktop, with that person's credentials | one shared server; each user signs in with the company IdP and gets their own role, tokens and container |
| An agent with a shell is an incident waiting to happen | Docker sandbox per chat or user, path jail, network allowlist and approval before a new host |
| Model spend is invisible until the invoice | per-user keys, budgets and rate limits through a LiteLLM proxy; estimated cost budgets without it |
| Free-form agents are unpredictable and cannot be audited | flows where the engine decides the path and the model works inside a step; runs resume after restarts |
| "What did the agent do, and who allowed it?" | audit hooks on every call and admin change, OpenTelemetry, Micrometer, JSONL traces |
| The JVM stack is an afterthought in agent tooling | plain Java 21, no framework in the core, optional Spring Boot starters |

## Features by capability

Status of each feature is in [Status](#status-implemented-experimental-planned).

| Capability | What you get | Docs |
|---|---|---|
| **Agent execution** | agent loop with streaming, sessions, steer / follow-up, sub-agents, skills, context compaction, stuck detection, verify-on-stop, plan-first mode; tools from Java code, MCP servers (HTTP, stdio) and REST APIs from an OpenAPI URL | [tools](docs/guides/tools.md), [MCP](docs/guides/mcp.md), [skills](docs/guides/skills.md) |
| **Workflows** | visual flow editor, JSON step graphs, human-answer steps, runs that survive restarts and resume without repeating steps | [flows](docs/guides/workflow.md) |
| **Security** | allow / ask / deny per tool pattern, human approval for writes, commands and new hosts, hooks that deny or rewrite, output sanitizing, encrypted token store | [security model](docs/enterprise/security-model.md), [hardened config](docs/enterprise/hardened-config.md) |
| **Identity** | OIDC sign-in, IdP groups mapped to roles, per-user OAuth for REST and MCP tools, per-user model keys or logins | [identity](docs/enterprise/identity-and-access.md), [provider auth](docs/guides/provider-auth.md) |
| **Sandboxing** | Docker sandbox per chat or user, hardened profile, remote Docker hosts, image allowlist per role, path jail, JavaScript sandbox without host access | [sandbox](docs/guides/sandbox.md), [JS](docs/guides/js.md) |
| **Cost governance** | per-user LiteLLM keys with budget, requests and tokens per minute and model lists; estimated `cost-budget`; per-role run limits | [LiteLLM](docs/guides/litellm.md), [role limits](docs/enterprise/role-limits.md) |
| **Audit and operations** | audit events, OpenTelemetry spans, Micrometer metrics, alerting, backup and restore, user data export and removal, multi-node deployment on SQL stores | [governance](docs/enterprise/governance-and-audit.md), [observability](docs/enterprise/observability.md), [backup](docs/enterprise/backup-and-restore.md), [deployment](docs/enterprise/deployment.md) |
| **Models** | Anthropic, Gemini, OpenAI-compatible (OpenAI, Grok, Qwen, vLLM, llama.cpp, Ollama), LiteLLM proxy, fallback chains, offline `fake` provider | [fake provider](docs/guides/fake-provider.md) |

> [!NOTE]
> JLLM is **not** a language model or an inference engine, and is unrelated to other projects named *jllm*
> (for example beehive-lab/jllm). It calls models over HTTP; those engines can serve as its backend. It is not a RAG
> toolkit either: use LangChain4j or Spring AI for retrieval and expose it as a tool
> ([JVM landscape](docs/comparisons/jvm-landscape.md)).

## Running it

Step by step, from the release zip or from source, on Linux, macOS or Windows:
[Quickstart](docs/getting-started/quickstart.md). The setup script also fetches GraalJS for the JavaScript sandbox
([JS](docs/guides/js.md#enabling)).

### The web platform

```sh
./run-web.sh          # release zip; run-web.cmd on Windows; http://localhost:8080
dev/run-web.sh    # from source; .ps1 / .cmd on Windows
```

This runs `webSafe`: loopback only, random passwords (the administrator's is logged once), every role in a Docker
sandbox without network, approval before writes and commands. Docker must be installed. The first argument, optional,
names another configuration. See [Configurations](docs/guides/configurations.md).

**A real setup is built with the guided setup** (`./run-setup.sh` in the release zip, `dev/run-setup.sh` from
source): a local browser wizard, `jllm-setup`. The shipped configurations are for testing; the wizard writes yours:

- the store (files, SQLite, MySQL or PostgreSQL), the sign-in mode and the OIDC provider;
- model providers, plugins, REST APIs and MCP servers, each with a connection test;
- the Docker image catalog, the roles (tools, sandbox kind, budget and limits) and the users;
- a security level (quick start, standard, hardened) and a review that lists every setting weaker than that level
  before anything is written;
- the start command, and a zip with the SQL script and start scripts for the target database;
- a Docker Compose zip ready to `docker compose up -d --build`: the configured jllm-web with its database
  (PostgreSQL, MySQL or SQLite), a Caddy TLS proxy and generated secrets, optionally 2 to 8 nodes with Redis and a
  MinIO snapshot store.

See [Guided setup](docs/getting-started/setup-wizard.md).

> `webSafe` is for testing on one trusted machine. Before serving other users or a network, build the configuration
> with the guided setup, then set what belongs to the server process (TLS proxy, bind address, encrypted token store,
> several nodes) with
> [Securing a jllm-web deployment](docs/enterprise/securing-and-enterprise-setup.md), with
> [Hardened configuration](docs/enterprise/hardened-config.md), [Deployment](docs/enterprise/deployment.md) and the
> [threat model](docs/enterprise/threat-model-and-acceptance.md).

### The terminal agent

```sh
./run-cli.sh          # release zip; run-cli.cmd on Windows
dev/run-cli.sh    # from source; .ps1 / .cmd on Windows
```

This runs `cliSafe`: writes and commands ask first, commands run in Docker with no host fallback, `.env` writes and
`rm -rf` denied. The first argument, optional, names another configuration. See [jllm-cli](jllm-cli/README.md).

> `cliSafe` is for testing. Before using it on real projects, review the [security model](docs/enterprise/security-model.md),
> the [sandbox](docs/guides/sandbox.md) and the [cliSafe settings](docs/guides/configurations.md#clisafe); never pass
> `--trust-project` for a folder you have not read.

### Embed the agent in your Java application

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

## How it compares

Qualitative, from each project's own public documentation; check theirs for current features. "Built in" means shipped
and enforced by the project itself, not achievable with extra code.

| | JLLM | OpenHands | LangGraph | CrewAI | LangChain4j | Spring AI |
|---|---|---|---|---|---|---|
| Language | Java 21 | Python | Python, JS | Python | Java | Java |
| Main shape | runtime + multi-user platform | coding-agent platform | graph orchestration library | multi-agent library | LLM library | LLM library for Spring |
| Multi-user server with SSO and roles | built in | enterprise edition | no (library; LangSmith is separate) | enterprise edition | no | no (use Spring Security) |
| Per-tool allow / ask / deny and approval | built in | confirmation mode | interrupts you wire up | you build it | you build it | you build it |
| Sandboxed execution | Docker per chat or user, path jail | Docker runtime | not included | not included | not included | not included |
| Durable, resumable workflows | flows, SQL-backed | event-stream sessions | checkpointers | flows | not included | not included |
| Per-user cost limits | via LiteLLM, plus estimated budget | no | no | no | no | no |
| Audit and telemetry | built in hooks, OTel, Micrometer | logs | via LangSmith or OTel | via integrations | listeners | Micrometer observations |
| RAG and vector stores | none (use as a tool) | limited | via LangChain | via tools | strong | strong |
| Provider breadth | main providers + any OpenAI-compatible + LiteLLM | broad via LiteLLM | broad | broad via LiteLLM | broad | broad |

Choose JLLM when the agent must run inside a Java organization under identity, approval and isolation rules. Choose
LangChain4j or Spring AI for retrieval and provider breadth (they combine with JLLM: expose them as tools). Choose
LangGraph or CrewAI when your team works in Python. Choose OpenHands for a ready-made software-engineering agent. More
detail: [JVM landscape](docs/comparisons/jvm-landscape.md), [harness comparison](docs/comparisons/harnesses-compare.md),
[why JLLM](docs/why-jllm.md).

## Status: implemented, experimental, planned

| Status | Meaning |
|---|---|
| **Implemented** | shipped, tested, documented |
| **Experimental** | works, but has narrow test coverage or tuning still open; expect changes |
| **Planned** | not built; nothing is scheduled ([roadmap](docs/enterprise/roadmap-and-limits.md)) |

| Feature | Status | Note |
|---|---|---|
| Agent loop, sessions, streaming, sub-agents, skills | Implemented | |
| Tools: Java, MCP, REST/OpenAPI with per-user OAuth | Implemented | stdio MCP servers are CLI only |
| Role permissions, human approval, hooks | Implemented | |
| OIDC sign-in and IdP group to role mapping | Implemented | one IdP; no native SAML, no SCIM |
| Docker sandbox per chat or user, path jail | Implemented | rootless Docker is a deployment requirement |
| Flows with persistence and resume | Implemented | the `who` label of a question is not enforced |
| Audit, OpenTelemetry, Micrometer, alerting | Implemented | |
| Backup, restore, user data export and removal | Implemented | automated restore tests on file, SQLite, PostgreSQL and MySQL; the manual restore exercise on a pilot store is still to be recorded |
| SQL stores (SQLite, MySQL, PostgreSQL), multi-node | Implemented | with `jllm.cluster=redis` any node serves any chat, and a run whose node dies goes on on another node |
| LiteLLM per-user keys and limits | Implemented | [guide](docs/guides/litellm.md) |
| `run_js` JavaScript sandbox | Implemented | limits are guesses pending eval data; GraalJS is fetched, not shipped |
| `shared-local` sandbox | Implemented | confined only on Linux with `bwrap` |
| Remote Docker hosts | Implemented | TLS with pinned certificate and IP filtering; no mutual TLS |
| Spring Boot starters | Implemented | no Quarkus starter |
| Messaging gateway (Telegram, Slack, ...) | Planned | |
| Vendor subscription logins for model providers | Planned | |
| Browser automation tool | Planned | |
| Image input to models | Planned | |
| Custom prompt templates (`/review ...`) | Planned | |
| Second OIDC provider, native SAML, SCIM | Planned | |
| Mutual TLS for remote Docker hosts | Planned | |
| External security audit and certification | Planned | none today |

## Quality

400+ test classes with [aggregated coverage](docs/coverage/README.md), CI with Docker sandbox isolation tests and
supply-chain checks, and an [evaluation history](eval/index.md) against real models graded
by checks and an LLM judge. Known limits, stated plainly: one OIDC provider, one global API key per model provider,
no external security audit ([roadmap and limits](docs/enterprise/roadmap-and-limits.md)).

## More documentation

- [Docs index](docs/index.md)
- [Guided setup](docs/getting-started/setup-wizard.md): the wizard that builds a real configuration
- [Why JLLM](docs/why-jllm.md) and [comparisons](docs/comparisons/jvm-landscape.md)
- [Security model](docs/enterprise/security-model.md)
- [Contributing](CONTRIBUTING.md), [Security policy](SECURITY.md), [License: Apache 2.0](LICENSE)
