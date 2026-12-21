# Quickstart

From nothing to an agent making a tool call, in a few minutes. The first run needs no API key and no network for the
model: the offline [`fake` provider](../guides/fake-provider.md) echoes your input and makes real tool calls, so you see
the approval gate work before you pay for a model.

## What you need

| | Release zip | Source checkout |
|---|---|---|
| Java 21 or newer (`java -version`) | yes | yes |
| Maven | no | yes |
| Docker | for shell commands in the terminal agent, and for the web app | same |

## 1. Get it and set it up (once)

Pick **one** column.

### From the release zip

Download `jllm-<version>.zip` and `setup.sh` / `setup.ps1` from
[Releases](https://github.com/kendarorg/jllm/releases) into the same empty folder, then run:

| Linux / macOS | Windows (PowerShell) |
|---|---|
| `./setup.sh` | `.\setup.ps1` |

It unzips into `jllm-<version>/`, asks which GraalJS edition to use for the JavaScript sandbox and downloads it. At the
end it offers the guided setup: answer no for now. Then `cd jllm-<version>`.

### From source

| Linux / macOS | Windows (PowerShell) |
|---|---|
| `git clone https://github.com/kendarorg/jllm && cd jllm` | `git clone https://github.com/kendarorg/jllm; cd jllm` |
| `dev/setup.sh` | `.\dev\setup.ps1` |

It downloads GraalJS and builds everything. It asks you to accept the Oracle GraalVM terms; to use the community
edition instead, which needs no terms but isolates scripts less, add `--edition community` (Windows:
`-Edition community`).

In the commands below, the release zip uses `./run-…` (Windows `.\run-….cmd`) and a source checkout uses `dev/run-…`
(Windows `.\dev\run-….ps1`).

## 2. Run the terminal agent, no key

| | Linux / macOS | Windows |
|---|---|---|
| Release zip | `./run-cli.sh --provider fake` | `.\run-cli.cmd --provider fake` |
| Source | `dev/run-cli.sh --provider fake` | `.\dev\run-cli.ps1 --provider fake` |

At the prompt:

| Type | You see |
|---|---|
| `hello` | `echo hello` |
| `!list` | the tools the agent may use |
| `!use read_file` | asks for the parameters, then makes a real tool call through the allow / ask / deny gate |
| `!help` | every command of the fake provider |

The agent works on the current directory. The default configuration, `cliSafe`, asks before every write and command,
and runs commands in Docker.

## 3. Use a real model

Set a key, then start the same command without `--provider fake`.

| Provider | Variable |
|---|---|
| Anthropic | `ANTHROPIC_API_KEY` |
| OpenAI | `OPENAI_API_KEY` |
| Gemini | `GEMINI_API_KEY` |
| Grok | `GROK_API_KEY` |
| Qwen | `QWEN_API_KEY` |
| Ollama, llama.cpp | none (`--provider ollama --model qwen3:8b`) |

| Linux / macOS | Windows (PowerShell) |
|---|---|
| `export ANTHROPIC_API_KEY=sk-...` | `$env:ANTHROPIC_API_KEY = "sk-..."` |
| `./run-cli.sh --provider anthropic` | `.\run-cli.cmd --provider anthropic` |

A hosted provider charges per token. Settings files and more options: [jllm-cli](../../jllm-cli/README.md).

## 4. Run the web platform

| | Linux / macOS | Windows |
|---|---|---|
| Release zip | `./run-web.sh` | `.\run-web.cmd` |
| Source | `dev/run-web.sh` | `.\dev\run-web.ps1` |

Open http://localhost:8080 and sign in as `admin`. The password is random and printed once in the startup log:
`Generated password for administrator 'admin': ...`. This is `webSafe`: loopback only, every role in a Docker sandbox
without network, approval before writes and commands. It is for testing on your own machine.

## 5. Next

| You want | Read |
|---|---|
| a real setup for other users (store, sign-in, providers, roles) | [Guided setup](setup-wizard.md): `run-setup` / `dev/run-setup` |
| the agent inside your Java application | [Embed in Java](embed-in-java.md), [Spring Boot](spring-boot.md) |
| deterministic multi-step processes | [Flows](../guides/workflow.md) |
| the shipped configurations (`cliSafe`, `webSafe`, `unsafe`) | [Configurations](../guides/configurations.md) |
| to serve it on a network | [Securing a deployment](../enterprise/securing-and-enterprise-setup.md) |

## If something fails

| Message | Fix |
|---|---|
| `GraalJS ... is not set up: run dev/setup` | run step 1 again |
| `missing ...jllm-cli-<version>.jar` | from source: `mvn -DskipTests package` |
| a command or the web app fails on Docker | start Docker (`docker info` must work) |
| `unknown configuration` | the first argument is a configuration name; flags start with `-` |
