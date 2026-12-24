# Configurations

Three ready-made configurations ship in the repository (`configs/`) and in the release zip (`configs/`).

| Name | For | Runners |
|---|---|---|
| `unsafe` | development only | IntelliJ `Web *` and `CLI *`; `run-web unsafe`, `run-cli unsafe` |
| `webSafe` | web application, testing | IntelliJ `Web Safe Apple\|Cubi\|Haiku`; `run-web` (default) |
| `cliSafe` | terminal, testing | IntelliJ `CLI Safe Apple\|Cubi\|Haiku`; `run-cli` (default) |

`run-web` and `run-cli` take the configuration name as an optional first argument, both in the release zip
(`run-web.sh|.cmd`, from `configs/`) and in a source checkout (`dev/run-web.sh|.ps1|.cmd`, from `configs/`).
Without it the safe one runs; `unsafe` must be named explicitly. From source the web app runs in `configs/<name>/tmp`
with its chats in `tmp/chats`, on a copy of `webauth/` and `config/` made there at the first start; the CLI works on the current directory.

Even `webSafe` and `cliSafe` are a baseline for one trusted user, not a ceiling: all three are for testing. A real
setup is built with the [guided setup](../getting-started/setup-wizard.md), which starts from a `.jllm` directory, a SQL
store, one of its ready-made setups or an empty draft. For shared or exposed deployments go
further with [Hardened configuration](../enterprise/hardened-config.md). `webSafe` runs `docker-isolated` with
`scope=user`: the user's chats share one container (see [Scope](sandbox.md#scope-one-container-per-chat-or-per-user)).

## unsafe

**Development only.**

- No folder trust.
- A local shell with full host access: no isolation.
- Default or logged passwords (`admin/admin`, `poweru/poweru`, `guest/guest`).
- Everything allowed.

The model can read, change or destroy anything the user running it can. Never expose it on a network and never use it on
data you care about.

## webSafe

- Loopback only (`server.address=127.0.0.1`).
- `jllm.web.use-real-password=true`: no default passwords; every user gets a random one at start and the administrators'
  are logged once.
- `jllm.store=file`.
- Roles `admin` and `user`, both with a `docker-isolated` sandbox (no network, container per user) and approval `ask`;
  see [Sandboxes](sandbox.md#the-web-a-sandbox-per-role). Docker must be installed.

## cliSafe

- `--mode default`: writes and shell commands ask first.
- `sandbox.backend: docker` with `localFallback: false`: commands run in a container, never on the host.
- `permissions.deny` for `.env` writes and `rm -rf`.
- No `--trust-project`.

## Not available yet

Applied to the safe configurations when they land: CLI folder trust, the virtual configuration provider
(`RemoteFileConfigProvider`), the `shared-local` sandbox and `jllm.chats-dir`.
