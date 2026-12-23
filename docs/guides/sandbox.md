# Sandboxes

A sandbox decides three things: where a chat works (the work directory), where agents keep temporary files (the scratch
directory) and how the `bash` tool runs commands. They are two independent layers, put together by `SandboxFactory`:

- **Layout**: where the chat lives on the host (work, scratch, history, delete). `CwdLayout` (CLI), `ChatDirLayout`
  (web), `DirLayout` (library default).
- **Runner**: how commands run. `LocalSandboxExecutor` (plain processes, no isolation) or `RemoteExecSandboxExecutor`
  (a long-running container with an HTTP daemon; the only isolated runner).

Commands are not the only thing a harness can run. The `jllm-js` plugin runs model-written JavaScript in a second,
independent sandbox ([The JavaScript sandbox](#the-javascript-sandbox-run_js)). It is not a runner: it is always present
next to whichever runner is chosen.

| Layout | Used by | Work dir | Scratch dir |
|---|---|---|---|
| `CwdLayout` | CLI | the project directory, for every chat | `<cwd>/.jllm/scratchpad/<chatId>/<agentId>` |
| `ChatDirLayout` | web | `<X>/<chatId>` | `<X>/<chatId>/.jllm/scratchpad/<agentId>` |
| `DirLayout` | library default | `<sandbox.tempDir>/<chatId>` | `<work dir>/<agentId>` |

| Runner | Selected by | Isolation |
|---|---|---|
| `LocalSandboxExecutor` | `sandbox.backend: local` (default) | none: commands run as the JVM user. For trusted single-user use only |
| `SharedLocalSandbox` | `sandbox.backend: shared-local` | minimal environment; `bwrap` confinement on Linux, none on Windows and macOS ([details](#sharedlocalsandbox-confined-processes-on-the-host)) |
| `RemoteExecSandboxExecutor` | `sandbox.backend: docker` | container, `standard` or `hardened` [profile](#profiles) |

`<X>` is the project directory given to the web application. `sandbox.tempDir` defaults to
`${java.io.tmpdir}/agent-harness`. There is no per-command docker runner any more: `sandbox.backend: docker` always means
the daemon runner, and the old `sandbox.docker.mode` key and `--docker-mode` flag are gone.

## The web: a sandbox per role

In the CLI the runner is one choice for the whole process (`sandbox.backend`). In the web application it is chosen
**per role** by an administrator, and the default is **none**: a role without a sandbox gets no file tools and no
`bash`. `RoutedSandboxExecutor` holds one runner per kind and picks the runner of each call from the chat's user and
their role. `jllm.sandbox` is ignored on the web (one warning is logged); `jllm.docker-*` and `sandbox.docker.*` stay
the defaults of the containers. The [guided setup](../getting-started/setup-wizard.md) sets the kind of each role and
the image catalog, and its review asks to confirm a kind weaker than the chosen security level.

| Kind | Runner | What the role's users get |
|---|---|---|
| `none` (default) | `DisabledSandboxExecutor` | nothing: every file tool and `bash` fails with an error that the model sees |
| `shared-local` | `SharedLocalSandbox` | files in the chat directory and `bash` on the server with a minimal environment, confined with `bwrap` on Linux (no network unless the role grants it); **not confined on Windows and macOS**, trusted users only. Plain `local` is not a role kind: it is rejected |
| `docker-isolated` | `RemoteExecSandboxExecutor`, `hardened` profile | a container with no network unless the role grants it, and resource limits; files and `bash` inside it |
| `docker-open` | `RemoteExecSandboxExecutor`, `standard` profile | a container with docker's default network; files and `bash` inside it |

Docker kinds also take the container scope (`chat` or `user`) and, for `docker-isolated`, the network (`none` or
`default`), plus the container `limits` and the `cleanup` policy of the role (see [Clean-up policy](#clean-up-policy-and-backups)).
The image comes from the role's [allowed images](#allowed-images-per-role) (a role with none gets `sandbox.docker.image`); the docker host from the [admin allowlist](#docker-hosts-main-and-per-user).

- **A refusal is a tool error, not a failure.** `SandboxDisabledException` reaches the model as the result of that call;
  it never offers to run locally (unlike docker being unavailable, see [Docker missing](#docker-missing)). The chat, its
  history and its directories keep working.
- **Safe defaults.** A chat without a user, a user or role that cannot be read, a stored value that does not parse, a
  failing lookup and a kind without a runner all resolve to `none`. The answer is cached for two seconds.
- **docker needs docker only when used.** Building the container runner does not touch docker, and the orphan sweep at
  start skips a missing docker. A role set to docker on a host without it affects only its own chats.
- **Where it is stored.** The `sandbox` key of the role settings: `roles.settings` (SQL) or the `sandbox` object of
  the role file: `{"sandbox": {"kind": "docker-isolated", "scope": "user", "network": "none", "limits": {"memory": "512m",
  "cpus": "1", "pidsLimit": 256}, "cleanup": {"idleMinutes": 30, "action": "backup-remove", "retentionDays": 14,
  "maxWorkspaceBytes": 1073741824, "maxImageBytes": 2147483648, "keepImages": 0}}}`. Unset fields keep the configured defaults; `limits`
  and `cleanup` are only kept for the docker kinds. A value that does not validate (memory such as `512m`, cpus a
  number, pids 8 to 65536, action `stop`/`backup-remove`/`remove`, no negative number) is refused with 400. An admin changes it in
  Administration, Roles, Sandbox, with `PUT /api/admin/roles/{name}` or `PUT /api/admin/roles/{name}/settings/sandbox`
  (an invalid value is refused with 400).
- **`run_js`** does not depend on the kind: it runs in the server's engine. Only the file calls a script makes follow the
  sandbox: refused for `none`, the chat directory for `local`, the container for the docker kinds.
- **Files tab.** For a role without a sandbox the file explorer answers 403.

## The interface

`SandboxExecutor` is four narrow parts: `Layout` (`location`, `workDir`, `scratchDir`, `chatStorage`, `sharedWorkDir`,
`deleteWorkDir`), `Exec` (`execute`, `environmentWhitelist`, `outputLogLimit`, `shell`, `displayPath`,
`shellDescription`), `SandboxFiles` (`files`: file access when the work dir is not on the host) and `Lifecycle`
(`allowLocalFallback`, `localFallbackActive`, `backup`, `clean`, `close`). See [EXTENDING §9](extending.md#9-sandbox).

## What every runner guarantees

- **Path jail for file tools.** `read_file`, `write_file`, `edit_file`, `glob` and `grep` are confined to
  `workDir(chatId)`; `..` and symlink escapes are rejected. With the local runner they run in the JVM, with the container
  runner inside the container.
- **`chatId` validation.** A chat id must match `[A-Za-z0-9._-]{1,64}` and cannot contain `..`, so it cannot leave the
  base directory.
- **Writable scratch.** Each agent of a chat (main agent and every sub-agent) has its own scratch directory, writable in
  every mode, including plan mode.
- **Timeouts.** `bash` uses `sandbox.timeoutSeconds` (default 120); the tool caps a requested timeout at 600 s. On
  timeout the process and its descendants are killed.
- **Bounded output.** The last 50 KB of output are kept; beyond that the output also goes to `bash-N.log` in the
  scratch directory. The log itself is capped (`outputLogLimit`, default 50 KB, `0` unlimited): it then
  holds the start of the output and ends with `[log truncated at N bytes]`, while the result holds the end.
- **Background children.** A command returns when its shell exits, with the shell's exit code, even if a background
  child (`cmd &`) still holds the output pipe: output is read for 2 more seconds, later output is discarded. Background
  children do not outlive the command, whether it exited, timed out or was cancelled. The local runner kills every
  process the command started: on Linux the command runs under `setsid` and every process of its session is found
  through `/proc` wherever it was re-parented (one that calls `setsid` itself escapes); on Windows and macOS the process tree is collected every 100 ms while the command runs,
  so a child started and orphaned within that interval can escape there. The daemon kills the process group (see
  [Lifecycle](#lifecycle)).
- **Links.** Deleting a work or scratch directory removes symbolic links and Windows junctions without following them.
- **Shell description.** `shellDescription()` is appended to the `bash` tool description and names the shell
  (`sandbox.shell` locally, default `cmd /c` on Windows, `zsh -c` on macOS, `bash -c` elsewhere; `sh -c` in the
  container), so the model writes matching syntax. A chat without the tool
  (policy, chat toggle, deny rule) is never told about a shell.

## Layouts

### `CwdLayout`: the project directory

Used by the CLI. The work directory is the real project directory for every chat, so the agent edits your files in
place.

- Scratch: `<cwd>/.jllm/scratchpad/<chatId>/<agentId>`. If the project directory is not writable (checked by creating
  a probe file), scratch and history fall back to `sandbox.tempDir`, still under the chat id.
- History: `<cwd>/.jllm/history/<chatId>/<agentId>/`.
- Deleting a chat removes its scratch directories only. The project directory is never touched.

### `ChatDirLayout`: one directory per chat

Used by the web application. Each chat is self-contained under a base directory:

```
<X>/<chatId>/              work dir
<X>/<chatId>/.jllm/     history, scratchpad, checkpoints
```

- Chats cannot see each other through the file tools.
- Deleting a chat deletes `<X>/<chatId>` entirely.

### `DirLayout`

The default when the builder is given no sandbox (`LocalSandboxExecutor.of(config)`): `<sandbox.tempDir>/<chatId>`.

## `LocalSandboxExecutor`: plain subprocess

A command runs as `cmd /c` on Windows or `bash -c` elsewhere, with the chat's directory as current directory. No
network, memory, CPU or process limits: commands can reach everything the JVM user can reach, and only the file tools are
jailed. A warning is logged at the first command.

**The local runner is for trusted single-user use only.**

A command on the host (no Docker) therefore sees the whole filesystem and the process environment, not just the work
directory; command grants are remembered per chat and a prefix grant covers plain arguments, see
[Permissions on the host shell](#permissions-on-the-host-shell).

- **Plan mode is advisory**, as in Claude Code: the file tools refuse to write outside the scratch directory, but a shell
  command can still write anywhere. There is no OS-level enforcement and no refusal of shell in plan mode. A real
  read-only plan mode needs the container runner.
- The web does not refuse shell on the local runner. An admin who runs the web on it accepts that `bash` runs on the host
  as the server user; the admin UI says so. Use `RemoteExecSandboxExecutor` for anything real.

The command inherits only `PATH`, `HOME`, `LANG` and `TERM` of the harness process (plus what Windows cannot start
without) unless the settings key `whitelistedEnvVars` names more, see [USAGE](../reference/usage.md#5-settings-file).
Names matching `JLLM_*`, `*API_KEY*`, `*SECRET*`, `*PASSWORD*` or `*KEY*` (any case) never pass, even when whitelisted.
The same applies to `toolsWhitelistedEnvVars` (MCP stdio servers). There is no "all" value.

## `SharedLocalSandbox`: confined processes on the host

Selected by `sandbox.backend: shared-local` and by the role kind `shared-local` in the web. For several users on one
machine without docker. It extends the local runner with:

- **Environment:** empty except `PATH` and `LANG`; `HOME` is the chat directory, `TMPDIR` the chat's scratch directory.
  `whitelistedEnvVars` does not apply. Never a secret.
- **Linux confinement (`bwrap`):** every command runs in bubblewrap: the chat and scratch directories read-write; `/usr`,
  `/bin`, `/lib*` and a few `/etc` files read-only (no `/etc/passwd`); private `/tmp`, `/proc` and `/dev`;
  `--die-with-parent`, `--new-session`; `--unshare-net` unless the role grants network (`network` is `default`, or
  `true`). Nothing else of the host is visible: not the web base directory, `webauth/`, the database or other chats.
- **Limits:** CPU time, memory and processes through `systemd-run --user --scope` and `prlimit` when present (defaults
  120 s, 2 GiB, 256), the command timeout, and the output cap (last 50 KB kept, spill log capped by
  `sandbox.outputLogMaxBytes`). Without either tool a warning says that only the timeout and the cap apply.
- **Fails closed on Linux:** `bwrap` is probed at startup. Missing or not working (for example user namespaces
  disabled): the CLI backend refuses to start, and so does the web when `shared-local` is the backend or any role uses
  it (the message names `bwrap`). Install `bubblewrap` to fix it. With `jllm.web.allow-missing-bwrap=true` (default
  `false`) the web instead logs an error and starts: roles of kind `shared-local` get no sandbox and their tool calls
  error. A role given `shared-local` later, with the property off, gets the same tool errors until `bwrap` works.
- **Taint:** shell output counts as outside content when the sandbox has network access (the role grants it, or the
  system is unconfined), so a later side effect asks. A plain host shell is not tracked.
- **Windows and macOS:** no confinement exists. The web refuses to start when `shared-local` is the backend or any role
  uses it, unless `jllm.web.allow-missing-bwrap=true` (unsafe, never on a shared host). With the flag a warning is logged and only the
  environment, HOME, TMPDIR and the limits that exist there (timeout, output cap, `ulimit -t` on macOS) apply: commands
  run as the server user on the host network.

### Permissions on the host shell

The path guard on shell commands (`..` segments that leave the work dir are refused, message `Command refused: it names
the path ...`) is a guard rail: only paths written with `..` are blocked, not absolute paths, variables or scripts.
Approving a command once stores nothing; only "allow for this chat" (`a`) stores a grant for the command, and a prefix
grant covers the prefix plus plain arguments, never operators or substitutions. Unattended runs (`--prompt`, piped
input, CI, or a role with `unattended`) deny every command that would ask, see the
[usage reference](../reference/usage.md#permissions-taint-and-unattended-runs).

## `RemoteExecSandboxExecutor`: a long-running container

Selected by `sandbox.backend: docker` (`--sandbox docker`). A container stays up and runs a small HTTP daemon,
`sandbox-agent.py` (Python standard library only). Every tool goes through it: `bash`, `read_file`, `write_file`,
`edit_file`, `glob`, `grep`. Files and installed packages survive between calls and a command does not pay container
startup. Each command is still a fresh `sh -c`: `cd` and exported variables do not carry over, and background jobs it
starts (`cmd &`) are killed when it ends (see [Lifecycle](#lifecycle)).

```sh
java -jar jllm-cli.jar --sandbox docker --docker-image maven:3-eclipse-temurin-21
```

The web does not take `--sandbox`: an administrator gives each role `docker-isolated` or `docker-open` (see
[The web: a sandbox per role](#the-web-a-sandbox-per-role)); the other `--docker-*` flags set the
container defaults, and the image comes from the role's [allowed images](#allowed-images-per-role).

The image must provide `python` (version 3) and `sh`; the default `python:3.12-slim` (pinned by digest in `HarnessConfig.Docker.DEFAULT_IMAGE`, never a floating tag) has both. For another image
without Python, install it or build an image on top. The repository builds no image (see [Sandbox images](sandbox-images.md) for building and publishing one); Docker pulls the configured one the
first time it is needed (the pull needs network on the host). The default image has no bash, git, compiler or Maven:
choose an image with the tools your agent needs, for example `maven:3-eclipse-temurin-21` for Java builds.

### Selecting and configuring it

Settings file (unset keys keep the defaults):

```json
"sandbox": {
  "backend": "docker",
  "localFallback": true,
  "docker": {
    "binary": "docker", "image": "maven:3-eclipse-temurin-21", "profile": "standard", "scope": "chat",
    "memory": "512m", "cpus": "1.0", "pidsLimit": 256, "user": "1000:1000", "network": "none"
  }
}
```

| Key | Default | Effect |
|---|---|---|
| `sandbox.backend` | `local` | CLI and library: `local` (no isolation), `shared-local` or `docker` (the container runner). The web ignores it: the kind is per role |
| `sandbox.localFallback` | `false` | allow continuing in a `shared-local` sandbox (never on the plain host) when docker is unavailable (asked per chat, see [Docker missing](#docker-missing)). Web: set per role by an administrator (`sandbox.localFallback` in the role), not by this key |
| `sandbox.docker.binary` | `docker` | CLI to call |
| `sandbox.docker.image` | `python:3.12-slim@sha256:...` | image of the container: the CLI's, and on the web the default of a role without allowed images. The shipped default is pinned by digest |
| `sandbox.docker.profile` | `standard` | `standard` or `hardened` ([Profiles](#profiles)) |
| `sandbox.docker.scope` | `chat` | `chat` or `user` ([Scope](#scope-one-container-per-chat-or-per-user)) |
| `sandbox.docker.network` | `none` | `hardened` only: `none` (no network) or `default` (docker's default network) |
| `sandbox.docker.memory` | `512m` | memory limit |
| `sandbox.docker.cpus` | `1.0` | CPU limit |
| `sandbox.docker.pidsLimit` | `256` | process limit |
| `sandbox.docker.user` | `1000:1000` | user in the container |
| `sandbox.docker.remote` | `false` | the docker daemon is on another machine; upload and back up the workspace |
| `sandbox.docker.remoteHost` | from `DOCKER_HOST` | address where the remote host's published ports are reached; `https://` prefix = TLS |
| `sandbox.docker.allowInsecure` | `false` | `true` accepts plain http to a non-loopback remote host (WARN logged); `false` serves a remote daemon over TLS (pinned certificate) |
| `sandbox.docker.tlsCert`, `tlsKey` | empty | operator certificate and key on the Docker host, served instead of a generated one |
| `sandbox.docker.bindAddress` | `0.0.0.0` remote, `127.0.0.1` local | IP the daemon port is published on |
| `sandbox.docker.allowedClients` | empty (refused when published on all interfaces) | list of CIDRs the daemon accepts |
| `sandbox.docker.runtime` | empty (Docker default) | OCI runtime passed as `--runtime` (e.g. `runsc` for gVisor, `kata`); letters, digits, `_`, `.`, `-` only; a change recreates the container |
| `sandbox.docker.seccompProfile` | empty (Docker default) | path of a seccomp profile JSON file passed as `--security-opt seccomp=<path>`; not validated beyond trimming (the file must exist wherever the container is created, which may be a remote Docker host); a change recreates the container |
| `sandbox.docker.apparmorProfile` | empty (no profile) | name of an AppArmor profile already loaded on the Docker host's kernel (`apparmor_parser -r -W`), passed as `--security-opt apparmor=<name>`; letters, digits, `_`, `.`, `-` only; a change recreates the container |
| `sandbox.docker.trustStore`, `trustStorePassword` | default JDK trust store | PKCS12/JKS file trusted for https daemon URLs |
| `sandbox.backups.path` | `.snapshots` under the chats directory | folder of the `local` workspace snapshot store when the stored snapshot settings name no path; web and library |
| `sandbox.docker.cleanup` | none | idle clean-up: `idleMinutes`, `action` (`stop`, `backup-remove`, `remove`), `retentionDays`, `maxWorkspaceBytes`, `maxImageBytes`, `keepImages`; see [Clean-up policy](#clean-up-policy-and-backups) |

The plan names the scope key `sandbox.remote.scope`; it is `sandbox.docker.scope` because `sandbox.docker.remote` already
means "docker daemon on another machine".

Command line, winning over the settings file. The CLI and the web application take the same flags
(`--flag value` or `--flag=value`):

| Flag | Meaning |
|---|---|
| `--sandbox local\|docker\|none` | backend; `none` (CLI only, `--mode auto` only): the local runner without the file and shell path jail, for use inside a benchmark container that is itself the sandbox |
| `--docker-image IMAGE` | image (CLI; the web takes it from the role's allowed images) |
| `--sandbox-profile standard\|hardened` | profile |
| `--sandbox-scope chat\|user` | scope; fixed for the session |
| `--docker-remote`, `--docker-remote-host ADDRESS` | docker daemon on another machine ([remote docker](#remote-docker)) |
| `--sandbox-clean` | CLI only: remove the container of the startup directory, print what was removed, exit |
| `--sandbox-clean-all` | CLI only: remove every CLI sandbox container, print what was removed, exit |

`SandboxFactory` is the one place that turns settings into a runner; CLI and web both call
`SandboxFactory.create(settings, config, layout, kind)`, so the selection rules cannot drift. `kind` is
`RemoteExecSandboxExecutor.Kind.CLI` or `WEB`.

### Sample seccomp and AppArmor profiles

Two ready-to-use baseline profiles ship under `docker/sandbox/`, each a deny list layered on top of Docker's own
defaults rather than written from scratch. They are starting points to copy and extend, not meant for production use
unmodified.

- **Seccomp** (`docker/sandbox/seccomp/jllm-sandbox.json`): Docker's own default seccomp profile with `mount`,
  `umount2`, `ptrace`, `reboot`, `init_module` and `delete_module` removed from the allow list. No host-side setup
  needed — point the setting straight at the file:

  ```json
  "docker": { "seccompProfile": "docker/sandbox/seccomp/jllm-sandbox.json" }
  ```

- **AppArmor** (`docker/sandbox/apparmor/jllm-sandbox.profile`): denies `mount` and raw network sockets on top of a
  `docker-default`-style baseline. Must be loaded into the Docker host's kernel once, before use:

  ```sh
  apparmor_parser -r -W docker/sandbox/apparmor/jllm-sandbox.profile
  ```

  then:

  ```json
  "docker": { "apparmorProfile": "jllm-sandbox" }
  ```

`.github/workflows/sandbox-isolation.yml` (manual, `workflow_dispatch`) proves both profiles are actually enforced,
independent of the harness.

### Profiles

Set by `sandbox.docker.profile`, per container.

| | `standard` | `hardened` |
|---|---|---|
| Network | docker's default | none (see below) |
| Memory, CPU, pids | limits from the settings | limits from the settings, per user and per chat |
| Root filesystem | read-only | read-only |
| Capabilities | all dropped (`--cap-drop ALL`), `no-new-privileges` | same |
| User | non-root `--user` | same |
| Writable | `/workspace`, `/tmp` (64 MB tmpfs) | same: nothing else |

`hardened` is meant for temporary or untrusted users. Docker cannot publish a port on a `--network none` container, so
the harness reaches the daemon of a no-network container through an exec tunnel: a loopback listener on the host that
relays each connection through `docker exec -i <container>` to the daemon's loopback port inside. The container has no
network beyond loopback. `network: default` gives a hardened container docker's default network and the published port
instead; that is a looser setting.

Every setting of a container (profile, memory, cpus, pids, network) can differ per user and per chat. The embedder
supplies a `SandboxPolicy` (chat id to settings); the web builds it from the role's sandbox (kind gives the profile,
plus scope and network), and a looser setting such as network on is an explicit admin grant. A reused container whose `jllm.config` label no longer matches is
recreated.

### Scope: one container per chat or per user

`sandbox.docker.scope`, resolved by `SandboxFactory`; the executor class is the same. The container is identified by a
key and keeps the usual per-chat structure inside.

| | `chat` | `user` |
|---|---|---|
| Container key | `chatId` | `userId` |
| Volume | one per chat, removed with the chat | one per user, persistent (named `jllm-<userId>`) |
| Work dir in container | `/workspace` | `/workspace/<chatId>` (same layout, one level down) |
| Chat delete | remove container and volume | remove `/workspace/<chatId>` only |
| Shared between chats | nothing | installed packages, caches, tools |
| Isolation | chat from chat | user from user; chats of one user share the container |
| Cost | many containers | few containers, idle reaping needed |

In `user` scope the chats of one user run commands in parallel in the same container, each in its own work dir. The
daemon takes the chat from the request header `X-Jllm-Chat` and roots the file tools at `/workspace/<chatId>` and its
scratchpad.

> **`scope=user` is a shared workspace, not a per-chat boundary.** All of a user's chats run in one container. The file
> tools are jailed to `/workspace/<chatId>`, but `bash` is not: a shell command can read or change any sibling chat
> directory under `/workspace` with an absolute path, and shares installed packages, caches and processes. Containers
> are still keyed by user, so this is no cross-user escape. Use `scope=chat` wherever one chat may handle untrusted
> input (web pages, MCP output, uploaded files) while another holds sensitive work.

In the web the scope is admin-only and decided per role (there is no group concept: a user has one role). A role names
the scopes it **allows** (`scopes`, with `scope` as the default): one allowed scope is used automatically; if both are
allowed each user picks one in Settings, Sandbox (`GET`/`PUT /api/me/sandbox`; the pick is stored as `sandboxScope` in
the user's settings and counts only while the role still allows it). A role with no `scopes` has just `scope` (null: the
configured default), no choice.

#### Changing the scope: migration

A scope change (an admin editing the role, or a user using the picker) moves workspaces; **only the workspace (the
files) is kept**, installed packages, caches and other container state are lost. The admin UI and the user picker warn
first, and the API refuses with `409` until `confirmMigration: true` is sent (inside the `sandbox` object of the role, or
in the body of `PUT /api/me/sandbox`). On confirm, for every user whose scope changes:

1. the commands running in their old containers are stopped (daemon `DELETE /exec`);
2. every affected workspace is backed up as a zip, whatever its quota (a workspace over the new quota is migrated
   anyway and flagged in the answer, `migration.<user>.overQuota`, and warned about: it has to be reduced);
3. the new layout is written into the backup storage (`/workspace` of a chat becomes `/workspace/<chatId>` of the user's
   container, or the reverse; files outside a chat directory in a `user` workspace are not kept), without a
   `docker commit` image, which would hold the old layout;
4. the old containers and the user volume are dropped and the old backups removed. The new container is created at the
   next use and restores from what was written in step 3.

A workspace that cannot be backed up, or a storage that fails, leaves its container and its backup where they are: it is
listed in `migration.<user>.failed`, the role (or pick) stays saved, and saving again retries. The backup stays until the
role's retention ends. Run it while the users are idle: a command started between the save and the move creates an empty
container in the new layout. The quota is advisory for shell commands: the file tools refuse writes over it, but a
`bash` command can still write past it. The sweep and the backup refusal are what enforce it.

CLI: there is a single OS user and the project is bind-mounted at `/workspace` when the container is created, so `user`
scope is keyed by user plus project path (the work dir stays `/workspace`). `chat` scope (default) is one container per
session, removed when the session ends. A `user` container survives between runs and is reused if running. The scope
is chosen with `--sandbox-scope` and cannot change mid-session. `/status` shows the sandbox: runner, profile, scope,
container key and name, work dir, and whether `run_js` uses the container storage.

### Plan mode, availability

- **Plan mode.** The agent runs `bash` in its scratch directory and the file tools refuse writes outside it, but the
  container cannot stop a command writing to `/workspace`: plan mode stays advisory for `bash`.
- **Availability.** Docker is checked at first use with `docker version`; success is cached, failure is retried.
- **Timeouts.** A command is killed in the container on timeout or cancellation.

When embedding the library:

```java
SandboxExecutor sandbox = new SandboxFactory().runner(new ProcessDockerCommandRunner())
        .create(settings, config, new ChatDirLayout(base), RemoteExecSandboxExecutor.Kind.WEB);
new AgentHarnessBuilder().sandbox(sandbox) …
```

`SandboxFactory` also takes `userOf` (chat id to user id, for `user` scope), `policy` (the `SandboxPolicy`),
`backupStore` (the `BackupRecordStore`), `snapshots` (the `Snapshots`: workspace snapshot store, policy and step links) and `onWarning`. `settings.applyTo(config)` copies the `sandbox.docker.*` keys
into `HarnessConfig.Docker`.

### Paths on Windows, WSL and macOS

The CLI mounts the project with `-v <source>:/workspace`; `DockerHosts.mountSource` turns the host path into what docker
takes: forward slashes (`C:\Data\p` becomes `C:/Data/p`, which Docker Desktop on Windows accepts), a WSL share seen from
Windows (`\\wsl$\Ubuntu\home\u\p`, `\\wsl.localhost\...`) into the Linux path the daemon of that distribution sees
(`/home/u/p`), and on macOS the firmlink aliases `/tmp`, `/var`, `/etc` into `/private/...`, which Docker Desktop shares.
Inside WSL with Docker Desktop's WSL integration `/mnt/c/...` is passed as is. A Windows path cannot be bind-mounted into
the docker of a plain WSL distribution (a different machine to docker): use remote mode there. Workspace snapshots are
stored under owners with `/` (`chat/<id>`, `user/<id>`) whatever the platform. The CLI `user`-scope container is named
`jllm-<os-user>-<first 12 hex of the sha256 of the canonical (symlink-resolved) project path>`, so one project has one
container per OS user; the full path is the label `jllm.path` and `/status` shows it. The conversions are unit tested
(`DockerHostsTest`); real-Docker tests (`DockerWslIntegrationTest`) stay opt-in and must run under a timeout.

### Layout of the container

| | CLI | Web |
|---|---|---|
| Container | `jllm-cli-<hash of the directory>[-<chatId>]` | `jllm-web-<chatId>` (chat scope), `jllm-web-<userId>` (user scope) |
| `/workspace` | bind mount of the project directory | `chat`: anonymous volume; `user`: named volume `jllm-<userId>`; not on the host |
| Scratchpad | `/workspace/.jllm/scratchpad/<agentId>` | `chat`: `/workspace/.jllm/scratchpad/<agentId>`; `user`: `/workspace/<chatId>/.jllm/scratchpad/<agentId>` |
| History, sessions, settings | `<project>/.jllm/history` on the host (visible through the mount) | `<X>/<chatId>/.jllm/history` on the host, outside the container |
| Deleting | `chat`: removed at session end; `user`: kept, see [cleaning](#cleaning) | `chat`: container and volume removed with the chat; `user`: `/workspace/<chatId>` removed |

- The docker daemon must be local, unless you allow [remote docker](#remote-docker): a remote `DOCKER_HOST` (or docker
  context endpoint) is refused otherwise, since the published port and the bind mount would not reach it.
- Labels: `jllm=1`, `jllm.kind=cli|web`, `jllm.owner=<container key>`, `jllm.config=<hash of image, profile, limits and
  daemon script>`.
- Sub-agents share the chat's container; each has its own scratch directory.
- The daemon script is passed in the `JLLM_AGENT_B64` environment variable of the container; no host directory is mounted for it.

### Deployment: rootless Docker, networks and egress

- **Docker socket.** The web runs the containers through the Docker CLI, so whoever controls the socket controls the host.
  Run it against **rootless Docker** (a daemon running as an unprivileged user): this is a deployment requirement, not
  something jllm checks. A rootful daemon on the same machine as the server makes any sandbox escape a host root escape.
- **Network rule.** `docker-isolated` keeps `network: none` unless the admin grants it. `docker-open` containers get a
  network of their own (never the default bridge) with docker's normal outbound access: reaching the cloud metadata
  address, the server's own network and any internal range is not blocked by jllm.
- **`curl` in `bash` is not covered by the SSRF guard.** The guard of `web_fetch` and the HTTP tools runs in the server
  process; a command in the container opens its own connections. When `web.blockLocalHost` or `web.blockExtraAddresses`
  is set, the shell tool also refuses command lines that name a blocked address (`ShellAddresses`: URLs, IP literals,
  host operands of common network programs). It is a text check: variables, scripts and run-time DNS names get past it.
  For `docker-open` (and `docker-isolated` with the network granted) **the admin must filter egress at the firewall or
  the docker host**: drop the metadata address
  (`169.254.169.254`), loopback and link-local, the private ranges the containers must not reach, and the docker host's
  own bridge addresses. Without that filter a `docker-open` role can probe your internal network.
- **Fallback.** `localFallback` is a per-role flag, off by default and settable by admins only: when docker is down the
  chat may continue in a shared-local sandbox (never as a plain host shell), only on Linux with a working `bwrap` unless
  the testing flag is set. Leave it off for roles whose files must not be touched by a weaker confinement.
- **Several nodes.** With the SQL store the containers are shared by the web nodes through their leases (see
  [Several web nodes](#several-web-nodes)); a run executes on one node and is seen and answered from every node with
  `jllm.cluster=redis` (see [Deployment](../enterprise/deployment.md)).

### Docker missing

By default (`sandbox.localFallback: false`) a tool call fails with the error and nothing runs on the host. When the
fallback is on (CLI: the setting; web: the role's `localFallback`, set by an administrator) the agent asks ("Docker is
unavailable: use the shared-local sandbox?", an approval dialog in the CLI and the web UI). If you agree, that chat uses
the host directories and a [`SharedLocalSandbox`](#sharedlocalsandbox-confined-processes-on-the-host) from then on (minimal
environment, bwrap-confined on Linux; never a plain host shell) and each tool result says so. If you decline, or the
shared-local sandbox cannot start (Linux without a working `bwrap`), the tool returns the error. The question is not
asked when the fallback is off or the run is not interactive.

### Remote docker

A docker daemon on another machine cannot bind-mount your project or be reached on `127.0.0.1`. Allow it explicitly:

```json
"docker": { "remote": true, "remoteHost": "192.168.1.45" }
```

or `--docker-remote --docker-remote-host 192.168.1.45` (CLI and web). `remoteHost` is the address at which this machine
reaches the ports the remote host publishes; blank, it is taken from `DOCKER_HOST` (`tcp://host:2375`) or the current
docker context's endpoint, else `127.0.0.1`.
The docker CLI itself still talks to the remote daemon through `DOCKER_HOST` or a docker context.

What changes:

- `/workspace` is a volume in the container in both front ends (nothing is mounted), and the daemon script is sent in the
  environment instead of being mounted.
- **Setup.** When a container is created, the workspace is uploaded: the CLI sends the project directory, the web sends
  the owner's last backup (see [Backup](#clean-up-policy-and-backups)) if there is one. Reusing a running container
  uploads nothing.
- **Backup.** The container's workspace is downloaded into the project directory (CLI; files are overwritten, files
  deleted in the container are not deleted locally) or into a snapshot of the owner in the [workspace snapshot store](#workspace-snapshot-store) (web, which also takes
  one after each step that may change files). It happens when the session ends
  (CLI exit, web shutdown), on `/sandbox backup`, and before `/sandbox clean`. Between backups the only copy is in the
  container: if the remote host loses it, those changes are lost. `--sandbox-clean` does not back up first. When the
  backup fails (e.g. the host has a symlink or junction where the archive has a directory: writing through it is
  refused), `/sandbox clean` and web shutdown keep the container and say how to recover (`docker cp`, or fix and retry).
- **The scratchpad is lost**: `.jllm/scratchpad` is neither uploaded nor backed up. The history is not lost: it is
  always on this machine (never in the container), so it is simply not part of the archive. Checkpoints
  (`.jllm/checkpoints`) travel with the workspace.
- Symbolic links and Windows junctions are not copied, and the backup never writes through one on the host.
  Executable bits are kept (by a `.jllm-exec` list in the archive).
- Large projects (`node_modules`, build output, `.git`) are uploaded whole: start the agent from a smaller directory or
  clean first.
- **TLS is automatic for a remote host** (`sandbox.docker.remote=true`, `allowInsecure=false`, the default). The daemon makes
  its own EC P-256 key, a self-signed certificate (`CN=jllm-sandbox`, valid for the longer of the backup `retentionDays` and 90 days, at most 398) and its token at start, in tmpfs
  (`/dev/shm/jllm`, mode 0600): they are not in the container environment, `docker inspect` or a backup image. The key
  never leaves the container. jllm reads the certificate and the token through `docker exec` (the Docker API channel is
  the trust root) and **pins the certificate by SHA-256 fingerprint**; the host name is not checked. There is no mutual TLS: the pinned certificate plus
  the `X-Jllm-Token` header is the authentication. The image needs `openssl` and the Python `ssl` module besides python3 and `sh` (the default
  `python:3.12-slim` has no `openssl` binary: build, push and use an image that has it, or use your own certificate; see
  [Sandbox images](sandbox-images.md)); the daemon refuses to start rather than serve plain http when TLS was requested. When the certificate has less than 10 minutes left (before a command, even while one runs) or 24 hours left (idle sweep), the daemon regenerates it in place (`POST /rotate-cert`) and the client re-pins the new one: background processes and running commands are untouched. Only if that fails is an idle container recreated
  (a user's volume stays; background processes are lost); a busy one is kept with a warning. Changed settings also replace the container. The daemon caps open connections (`JLLM_MAX_CONNECTIONS`, 64), drops idle ones (`JLLM_IDLE_TIMEOUT`, 60 s) and limits request bodies to 16 MiB (`JLLM_MAX_BODY`), 256 MiB for file upload and workspace restore (`JLLM_MAX_UPLOAD`).
- `sandbox.docker.tlsCert` / `tlsKey`: your own certificate and key (paths **on the Docker host**, mounted read-only). The
  daemon serves them instead of generating, and jllm uses `trustStore` and normal host name verification (use a
  certificate for the Docker host name). The daemon reloads the files from disk without a restart when jllm asks (idle
  sweep, or within 24 h of expiry): replace the files in place. A reload that fails keeps the old certificate. jllm warns
  once per container when the certificate has less than 14 days left, and never recreates the container for it.
- `sandbox.docker.bindAddress`: one IP the port is published on (default `0.0.0.0` for a remote host, `127.0.0.1` locally).
  `sandbox.docker.allowedClients`: CIDRs the daemon accepts, checked before the TLS handshake (empty is refused on a daemon published on all interfaces: set CIDRs, a private `bindAddress`, or `0.0.0.0/0` and `::/0` to accept everyone on purpose). Behind the
  Docker userland proxy or Docker Desktop the daemon sees the bridge gateway, not the client, so this is defence in depth:
  on a real environment use a private `bindAddress` and a firewall / security group. This is IP filtering, not authentication. If jllm cannot reach its own new container it reports the proxy / allow-list problem.
- `remoteHost` may carry a scheme: `"https://docker.example.org"` means a TLS-terminating proxy in front of a plain
  daemon (JDK trust store, or `trustStore` / `trustStorePassword`).
- `sandbox.docker.allowInsecure=true` is the explicit opt-out: plain http to a non-loopback host (one WARN per host). Loopback
  http is always allowed. A plain `tcp://` `DOCKER_HOST` makes the pin worthless (the exec channel can be altered): jllm
  refuses it unless `allowInsecure=true`; secure the Docker API with TLS (`DOCKER_TLS_VERIFY=1`) or use `ssh://`. Whoever holds the Docker API credentials controls every sandbox host they reach and all users' containers on it. The exec tunnel of no-network containers stays plain (it never
  leaves the machine).

The daemon's `GET /backup` (zip of the workspace) and `POST /setup` (zip to extract, overwriting; names that leave the
workspace are refused) do the transfer.

### The project directory in the CLI: what stays read-only

The CLI mounts the project read-write at `/workspace`. After that mount, these parts are mounted read-only
(`--mount type=bind,...,readonly`), so a command in the container cannot make the host execute code or change its
configuration; git (add, commit, branch, checkout, merge, stash) keeps working:

- `.git/hooks` and `.git/config`, and the same for every submodule git dir under `.git/modules` (enumerated when the
  container is created);
- `.jllm`, with `.jllm/scratchpad` read-write on top of it (`.jllm/history` is written by the host only).

A directory missing on the host is covered by a read-only `--tmpfs`, so the container cannot create one that the host
would read next time. A mount point cannot be renamed or removed from inside, so `git config`, `git remote add` and
upstream tracking writes (they rename `config.lock`) fail in the container; run them on the host. A worktree (`.git` is
a file pointing outside the project) is not mounted and git does not work in the container.

As a second line, before and after each command the CLI compares `.git/config`, `.git/hooks/**`, the submodule
equivalents and `.jllm/**` (without `scratchpad`, `history`, `checkpoints`); a difference is restored and reported as a
warning. The comparison fails closed: when a protected path cannot be read before the command, the command does not run
(exit code 126, `Command refused: protected project files could not be read`); when one cannot be read, removed or
restored afterwards, the result is exit code 126 with a `SECURITY:` message naming the paths (the command's own exit
code is in the message): inspect them before running git or jllm in that project.

When files come back from a container to the host (remote docker backup, web backup), `.jllm/**` and `.git/**` are
skipped, also when spelled so that a case-insensitive or Windows file system would resolve them there (`.GIT`, `.git.`).
The archive is extracted into a staging directory inside the destination and every destination path is checked first;
only then are the files moved in place. A bad or truncated archive, an entry escaping the destination or a link in the
way leaves the destination as it was; only a failure of the final moves (disk full, permissions) can leave part of the
files replaced.

### Security

The daemon listens on the container's port 8080, published on `127.0.0.1` only (`-p 127.0.0.1::8080`, random host
port); a hardened no-network container publishes nothing and is reached through the exec tunnel. Every request,
`/health` included, must carry a per-container token:

1. Before starting a container the harness hashes a random UUID with SHA-256; the hex digest is the token.
2. It is passed as the environment variable `JLLM_TOKEN` and sent by the harness in the header `X-Jllm-Token`.
3. The daemon compares it in constant time. A missing or wrong token gets an empty `401`; nothing is executed and the
   token is never logged.
4. The daemon removes every `JLLM_*` variable from the environment of the commands it starts, so `env` in `bash` does not
   show the token.
5. The token is not stored in a file. A reused container's token is read back from `docker inspect`; a recreated
   container gets a new one.

This keeps other local processes and other users of the machine from driving the daemon. It does not protect against code
running inside the container, which already has the sandbox's access. There is no TLS (plain HTTP on localhost) and no
user accounts.

### Lifecycle

Containers are held by the `ContainerRegistry` (get-or-start per container key, resource limits, idle sweep);
`RemoteExecSandboxExecutor` asks it for the container and deals only with the chat's work dir.

- The container starts on the first tool call and the harness waits for `/health`.
- **CLI.** `chat` scope: the container is removed when the session ends (after a backup in remote mode; a failed backup
  keeps it). `user` scope: left running on exit. Next run: running, reuse it; stopped, `docker start`; missing,
  create. If its `jllm.config` label differs from the current settings (image, profile, limits, daemon script), it is
  recreated and a warning is printed: background processes and tools installed in it are lost, project files are not
  (they are in the bind mount).
- **Web.** `chat` scope: the container is removed on chat delete and on shutdown. `user` scope: only `/workspace/<chatId>`
  goes with the chat; the container and volume stay until the clean-up policy removes them or the user is dropped. At
  startup, `jllm.kind=web` containers whose chat (or user) no longer exists are removed. CLI containers are never touched
  by that sweep. A new volume is handed to the container user with a one-off `chown` before the daemon starts.
- A command runs in its own process group. It finishes when its shell exits, not when its output pipe closes: a
  background job that inherited the output does not keep it running (its output after the shell exited is discarded).
  Once the result is read the harness releases the command (`DELETE /exec/{id}`), which kills the whole process group:
  background jobs do not outlive the command that started them, whether it finished, timed out or was cancelled. Only
  a process that leaves the group (`setsid`) survives. The container stays up.

### Several web nodes

With the SQL store the web nodes share one lease table, `sandbox_leases` (one row per owner key: container, docker host, node, last use, lease end). No sticky sessions are needed for the containers: any node reaches any user's container. It finds it by its Docker labels and reconnects with the token and certificate read from it, so a restarted node reattaches from the row and the labels alone.

- **Lease first.** A node takes the lease (2 minutes, renewed while it uses the container) before it creates, recreates, starts over or stops a container. Two nodes creating the same container are settled by Docker's unique name (the loser attaches). A node that does not hold the lease of a live node uses the container as it is, even when it was made with other settings or by another build (a rolling upgrade: `agentHash()` is part of the config hash), and never removes it; when it is missing or does not answer, it waits up to 10 s for the holder.
- **Clocks.** Every lease time and last use is the database's (read in the same transaction as the statement), never a node's clock: a node whose clock is off neither steals a live lease nor keeps a dead one. The idle sweep compares on the same clock.
- **Node id and liveness.** The node id is `jllm.cluster.node-id`, by default the host name: stable across restarts, so a restarted node finds its leases again. Each node holds a liveness lease in the cluster (`node:<id>`, 5 s, renewed every 1.5 s); a second live process with the same id is refused at start. A process that does not hold its liveness lease (Redis was down at its start, or another process holds its id) uses no container, takes no lease and fails readiness until it holds it; one whose id another process holds stays that way. Two processes on one host need their own `jllm.cluster.node-id`.
- **Dead holders** (`jllm.cluster=redis`). A node whose liveness lease expired is dead: another node that uses one of its containers takes the lease over at once, without waiting for it to run out. The leader sweep (below) stops a dead node's container nobody used for 2 minutes (data and volume stay; the next use starts it again). With `jllm.cluster=memory` the liveness of other nodes is unknown: a container is taken over only when its lease expired, and one nobody uses after its holder died is reaped once a node uses it again.
- **Idle sweep.** Per node, over the containers this node uses: it reaps a container only when it can take the lease (free, expired, its own, or its holder dead), the last use of any node is older than `idleMinutes`, and no command runs in it on this node; the row is deleted on removal.
- **Host sweep.** At start and every `jllm.sandbox.sweep-minutes` (default 5; 0: at start only), each docker host (the main one and the allowlist) is swept by one node, the holder of the cluster lease `leader:sandbox-sweep:<host>`: it removes the chat containers of deleted chats and the user containers of deleted users, never a container whose lease a live node holds, and stops the idle containers of dead nodes.
- **Users.** Disabling or deleting a user stops or removes their containers on every docker host from the node that handles it; the other nodes are told through the cluster signals and drop their connections to them.
- **What stays per node, and why.** The exec tunnel of a container without network is a `docker exec` process of the node that uses it: each node opens its own. The local fallback (`localFallback`) runs on the node's own disk, so a chat that fell back stays on that node. The operator-certificate expiry warning is given once per node. A workspace over its quota is flagged by the quota check of the node holding the container and, with `jllm.cluster=redis`, shared through the cluster (15 minutes, renewed by each check), so every node refuses the writes.
- **Certificates.** When a node rotates the certificate of a container in place, another node whose pinned certificate no longer matches connects again (the failed handshake ran nothing) and pins the new one.

Without the SQL store the table is in memory and nothing changes. Waits on the store or on a create race last at most 10 s, then the call fails with a clear error.

### Clean-up policy and backups

Web. The registry runs a periodic sweep over idle containers and applies the clean-up policy of the role the user acts
under. There is no global cap: reaping is by role policy only.

| Field | Meaning |
|---|---|
| `idleMinutes` | inactivity before the action; `0` = never |
| `action` | `stop`, `backup-remove` (back up, then remove; restored on next use) or `remove` |
| `retentionDays` | how long a backup is kept |
| `maxWorkspaceBytes` | quota of the workspace volume (default 1 GiB, `0` = no limit), checked at backup and by the sweep; a backup over it is refused and the container kept. Docker has no portable volume quota: it is enforced by these checks, not by the filesystem. File tools refuse writes over the quota; shell commands are not blocked (documented limit, by decision). The daemon's own upload limit (`JLLM_MAX_UPLOAD`, restore and file-write size) is set from this value at container creation, so a workspace a backup is allowed to save is never one a restore then refuses. Set globally (`sandbox.docker.cleanup.maxWorkspaceBytes`, as MB in the setup wizard) or per role (Administration, Roles, Sandbox) |
| `maxImageBytes` | largest `docker commit` image kept (default 2 GiB, `0` = no limit); over it the image is removed and only the workspace zip is kept. Set globally (`sandbox.docker.cleanup.maxImageBytes`, as MB in the setup wizard) or per role (Administration, Roles, Sandbox) |
| `keepImages` | backup images kept besides the newest one (default `0`, at most 100). Each backup commits a new image (`jllm-backup/<kind>-<owner>:g<generation>`); once its record is stored, the owner's older images on that docker host beyond this number are removed. Only the newest is used to start a container: older ones are for manual recovery. Set globally (`sandbox.docker.cleanup.keepImages`, also in the setup wizard) or per role (Administration, Roles, Sandbox) |

A workspace found over `maxWorkspaceBytes` (by the sweep, or after a scope migration) is flagged: the file tools refuse
writes to the work dir with a clear error until the workspace is under the limit again (checked by the next sweep). Reads,
the scratch directory and the shell stay available so the user can delete files; the shell is not blocked, so the limit
on writes is for the file tools only.

The sweep never touches a container with a command running: the registry counts the commands in flight per container, and
the idle time starts when the last one ends. The policy in force is the one of the role of the user when the container was
started. Admins edit it in Administration, Roles, Sandbox (limits and clean-up fields). **Secrets written into a container
(files, environment of a shell, installed credentials) end up in its committed image**: keep them out, or set a low
`maxImageBytes` / `retentionDays`, keep `keepImages` at 0 (older images hold them too), or use `action: remove`.

A user with several roles selects the role in the UI; through the API (no selection) the first role in alphabetical
order is used.

Backup is both: a **workspace snapshot** (the daemon's `GET /backup` zip, in the workspace snapshot store, owner
`chat/<id>` or `user/<id>`) and a **`docker commit` image** (keeps installed packages, tied to the docker host that made
it). A `BackupRecord` (image, snapshot id, docker host, timestamp, expiry) is stored per owner (the chat in `chat` scope,
the user in `user` scope) in a `BackupRecordStore`: a JSON file by default, the table `sandbox_backups` on the web with SQL
storage (`SqlBackupRecordStore`; the column `tarball` became `snapshot` in schema version 15). The daemon's backup answer
is streamed to a temporary file in `.backup-tmp` under the chats directory (capped by the workspace quota), never held in
memory, and deleted once stored.

- A backup is a new generation: the snapshot and the image (its own tag) are complete before the record names them. If
  storing the record fails, the new image is removed and the previous record, with its snapshot and image, stays valid.
  Older images are then pruned (`keepImages`); an image left on another docker host by the previous record is removed.
- A record file that exists but cannot be read is an error, never "no backup": the container starts from the newest
  snapshot instead of the image, the expiry sweep skips the owner (logged at ERROR), and the owner's images are named in
  the log for manual removal.
- On next use the record is looked up and the image is recycled to start the container; the **newest snapshot** of the
  owner restores the workspace (a volume is not part of the image), on any node and any docker host.
- When the retention of the record expires, every image generation and the record go; the owner's snapshots go too,
  unless the owner was used since (a newer snapshot exists): those are left to the snapshot retention.
- When a user is dropped, all their data goes: containers, volumes, snapshots, step links, images and records. No backup
  outlives the user.
- **Download.** The role setting `downloadBackups: true` (in the `sandbox` key; only an admin can edit roles, and it
  defaults to false) lets its users download the zip with `GET /api/me/sandbox/backup?chat=<id>`, the newest snapshot of
  the owner; `POST /api/me/sandbox/backup {chat}` backs the container up first. The server derives the owner from the
  caller's own chat (`chat/<id>`, or `user/<userId>` in `user` scope, which holds all their chats) and checks that the
  stored record belongs to the caller: another user's chat or archive answers 404, and an admin gets no one else's.
  A role without the permission answers 403.
- When an admin (or the user) changes the scope, the workspace moves into the new layout, see
  [Changing the scope](#changing-the-scope-migration).

### Workspace snapshot store

Where the workspaces of the web containers are kept when no container holds them, shared by every node
(`libs/core/jllm-snapshot`, port `WorkspaceSnapshotStore`: `save`, `restore`, `list`, `latest`, `owners`, `delete`,
`deleteOwner`, `applyRetention`, `ping`). It stores files only; which conversation step a snapshot belongs to is a row of
`workspace_snapshots` in SQL (`SqlSnapshotLinks`: chat, step, reason, owner, snapshot id, backend, time, size, bytes
added, duration; in memory with the file store).

- **Backends.** `local` (a folder: tests, one machine, or a folder every node mounts), `s3` (any S3-compatible bucket:
  AWS, MinIO, R2, Wasabi; REST with Signature V4, no SDK) and `restic` (the `restic` command on the node, any of its
  repositories: folder, S3, SFTP, REST server, rclone). `local` and `s3` store each file of a workspace once per owner,
  compressed and named by a keyed hash of its content, plus one manifest per snapshot: a snapshot after a small change adds
  the changed files and a manifest. restic deduplicates by itself (the zip is given on its standard input, rewritten
  without compression and without times so unchanged files deduplicate); its data goes at the next prune (retention).
- **Encryption.** Inside the store, with a key the operator controls: `JLLM_SNAPSHOT_KEY` (32 random bytes in base64, e.g.
  `openssl rand -base64 32`), and `JLLM_SNAPSHOT_KEY_OLD` (comma separated) for keys that only decrypt (rotation: set a new
  key, list the old one until its snapshots are gone). `local` and `s3` use AES-256-GCM in 64 KiB chunks, each object
  naming its key by an id, so a wrong or missing key fails clearly; names and sizes of files never appear in the store.
  restic gets a password derived from the key. Without `JLLM_SNAPSHOT_KEY` a `local` store generates a key into
  `.snapshot-key` next to the chats (fine for one machine; set the variable on a cluster); `s3` and `restic` refuse to
  start without it. Losing the key loses the snapshots.
- **Selection.** Like the providers and the docker hosts: Administration, Snapshots, or
  `GET`/`PUT /api/admin/sandbox/snapshots` (admin only; stored as the host section `web.snapshots`):

  ```json
  {"settings": {"backend": "s3",
    "s3": {"endpoint": "https://s3.eu-west-1.amazonaws.com", "region": "eu-west-1", "bucket": "jllm", "prefix": "ws/",
           "accessKey": "env:SNAP_AK", "secretKey": "env:SNAP_SK", "pathStyle": false},
    "retention": {"keepLast": 50, "maxAgeDays": 30}, "perStep": true},
   "copyLatest": true}
  ```

  `restic` takes `{"repository": "s3:https://host/bucket/jllm", "command": ["restic"], "env": {"AWS_ACCESS_KEY_ID":
  "env:RK", "AWS_SECRET_ACCESS_KEY": "env:RS"}}`. Secrets are `env:NAME` references (`s3.secretKey`, `s3.sessionToken`,
  and every restic variable whose name says key, secret, token or password). A new store is opened and pinged before it is
  saved (a wrong endpoint, credential or missing variable answers 400 and the store in force stays); `copyLatest` (default
  true) copies the newest snapshot of every owner into it first. The change reaches every node through the settings
  signal. Absent, the store is `local` in `sandbox.backups.path`, else `.snapshots` under the chats directory.
  `GET /api/admin/sandbox/snapshots/chats/{chatId}` lists the snapshots of a chat's steps.
- **Per-step snapshots.** Every tool is labelled read-only, file editing or other (`ToolKind`): the shell, scripts, MCP
  and REST tools that are not read-only count as possibly changing. After a round of tool calls in which one that is not
  read-only ran, and at the end of the run when a change is not stored yet, the harness asks the runner for a snapshot
  (`Lifecycle.snapshot(chatId, step, reason)`, step = the number of messages of the chat). Only between tool calls, never
  while one runs: a container with a command in flight (another chat of a `user`-scope container) answers busy and the
  next boundary tries again. `perStep: false` keeps only the end of a run and the backups. A failed snapshot is a warning;
  the run goes on. The cost is a download of the workspace from the container per changing step: keep large dependency
  trees out of the workspace or turn `perStep` off.
- **Restore.** A new container (another node, a restarted node, a killed container) starts from the owner's newest
  snapshot, so it has the workspace of the last step that took one.
- **Failover.** When a node dies in the middle of a step, the node that takes its run over
  ([Deployment](../enterprise/deployment.md)) puts the workspace back to the snapshot of the run's last boundary
  (`Lifecycle.restoreSnapshot(chatId, step)`), when the dead node took one there: in a `chat`-scope container the
  running commands are stopped and the workspace replaced (files made since are removed); in a `user`-scope one only
  `/workspace/<chatId>` is replaced and the other chats' commands go on. `.git` and `.jllm` are left as they are (snapshots
  do not hold them). Without a snapshot of the last boundary (`perStep: false`, the container was busy, the snapshot
  failed) the workspace is left as the dead node left it and the agent is told an interrupted edit may be half done.
- **Retention.** Every hour on one node (cluster leader of `snapshot-retention`): per owner, snapshots beyond `keepLast` or
  older than `maxAgeDays` go (0: no limit), never the newest. Content no snapshot uses is deleted a day after its last
  write (a concurrent save may be reusing it).
- **Readiness.** `/api/health/ready` includes the store (`snapshots`) when a role uses a docker sandbox.
- **Upgrade.** The workspace tarballs of the former storage (`.backups/chat/<id>.bin`, `.backups/user/<id>.bin` under the
  chats directory or in `sandbox.backups.path`) move into the snapshot store at start, one snapshot each, and are deleted.
- **On a cluster** every node must reach the same store: a `local` folder only if every node mounts it (a warning at
  start says so). With the docker sandboxes no node keeps workspace files: uploads are written into the container, the
  workspace lives in its volume and in the store. The `shared-local` sandbox works in the chats directory of one node:
  its chats need sticky routing (a warning at start when a role uses it on a shared cluster).

### Docker hosts: main and per user

The admin configuration holds an **allowlist of named docker hosts** (stored section `web.dockerHosts`, edited in
Administration, Docker hosts, or `GET`/`PUT /api/admin/sandbox/docker-hosts`):

```json
{"main": "east", "hosts": [
  {"name": "east", "host": "tcp://east:2376", "trustStore": "/etc/jllm/east.p12", "trustStorePassword": "env:EAST_PW"},
  {"name": "west", "host": "ssh://jllm@west"}]}
```

- `main` names the entry every user gets; without it the web uses the `DOCKER_HOST` of the process (or the docker context).
- Each entry has its own truststore (PKCS12 or JKS) for the https sandbox daemons on that host; the password is an `env:NAME`
  reference, never the secret. `allowInsecure` allows plain http to the daemons of that host (trusted network only). A host
  that is not this machine is treated as [remote docker](#remote-docker) (its published ports are reached over the network).
- A **per-user override** names an entry (`PUT /api/admin/users/{id}/docker-host`, admin only; the Users tab has a select).
  It stores `dockerHost` in the user's settings. It can never be a free URL: an unknown name is refused (400), an entry a
  user points at cannot be removed, and an override that no longer names an entry is ignored.
- The registry resolves the host per user, then the container key. Changing a host does not move running containers. Backups
  record the host they were made on; a `docker commit` image is only reused on that host, the archive restores anywhere.
- `placement: least-loaded` spreads the users without an override over every entry instead of `main`: an owner goes to the
  host with the fewest containers (lease rows) when its first container is made, and stays there (its lease row, or its
  container or volume found on a host, keeps it); a running container never moves.
- The host sweep (at start, then every `jllm.sandbox.sweep-minutes`) visits the main host and every host of the allowlist
  (each once, even if listed twice), one leader node per host, removing the chat-scope containers whose chat is gone and the
  user-scope ones whose user is gone, never one whose lease a live node holds (see [Several web nodes](#several-web-nodes)).
  A host that cannot be reached is skipped with a log line and the others go on. The sweep only runs `docker ps`, `stop`
  and `rm` against each endpoint, so the per-host truststore is not used by it.

#### A lost docker host

When a host of the allowlist is gone, an admin marks it **lost** (Administration, Docker hosts, "Host lost", or
`POST /api/admin/sandbox/docker-hosts/{name}/lost`; also `"lost": true` on the entry in a `PUT`). Then:

- The entry stays listed with `"lost": true`. Nobody is placed on it: it leaves the `least-loaded` pool, and an
  override naming it is ignored (the user gets the main host or the pool). The main host cannot be marked lost (choose
  another main first), nor the last host of a `least-loaded` pool.
- Every lease row on the host is released and every node forgets its containers there (signal `sandbox.host-lost`). No
  Docker call is made to the host.
- The next use of each owner creates its container on another host and uploads the owner's newest
  [snapshot](#workspace-snapshot-store); a `docker commit` image made on the lost host is not used. What changed after that
  snapshot is lost (with per-step snapshots: at most the step that was running). The answer lists each owner moved with
  the snapshot it starts from (`null`: none, it starts empty); audited as `docker-host.lost`.
- Whenever the lost host answers again, its sweep leader removes the web sandbox containers, the `jllm-*` volumes and the
  `jllm-backup/*` images left on it: their owners live elsewhere now, and a container or volume found there would draw
  its owner back to stale files.
- "Use again" (`DELETE .../{name}/lost`, or clearing `lost` in a `PUT`) is refused (409) until the host answers and holds
  no web sandbox container nor `jllm-*` volume, that is after such a sweep. Audited as `docker-host.restored`.

The mark is set by an admin, not by the application: a host that does not answer for a while may only be restarting,
and recovering it costs the work since the last snapshot. A host that is not in the allowlist (the process's own
`DOCKER_HOST`) cannot be marked lost.

### Status of the web features

| Part | State |
|---|---|
| Layout/runner split, `SandboxFactory`, profiles, scope, `ContainerRegistry`, backups with `docker commit`, `BackupRecordStore`, clean-up sweep, `SandboxPolicy`, CLI flags and `/status` | implemented (core, CLI) |
| Web wiring: `userOf`, `SandboxPolicy` seam, orphan sweep | implemented |
| Sandbox per role (`none`, `local`, `docker-isolated`, `docker-open`, scope, network), stored in `roles.settings`; role editor with the local-runner warning | implemented |
| Workspace snapshot store (`local`, `s3`, `restic`; encrypted; incremental), per-step snapshots linked in SQL (`workspace_snapshots`), admin selection; SQL `BackupRecordStore` (`sandbox_backups`) wired in the web | implemented |
| Role limits (memory, cpus, pids) and clean-up policy (idle time, action, retention, workspace quota, image cap), validated on save, with the sweep skipping busy containers; admin allowlist of docker hosts, main host and per-user override, with their admin UI | implemented |
| `UserLifecycle` (cleanup steps run by the admin delete API and the expiry sweep; the sandbox step drops containers, volumes, snapshots and backup records of the user on every allowlisted docker host); allowed container images per role with their mode (isolated or exposed), digest pinning, admin UI | implemented |
| Allowed scopes per role and the user's picker (Settings, Sandbox); workspace download endpoint and the `downloadBackups` role permission; scope-change warning, confirmation and migration of the workspaces (admin role editor and user picker) | implemented |

### Allowed images per role

On the web the image of a container comes from an admin list, not from one server-wide setting (`jllm.docker-image` is
gone). The admin edits it in Administration, Images (`GET`/`PUT /api/admin/sandbox/images`, admin only), stored as the host
section `web.sandboxImages` of the settings: `{"images": [{"name": "safe", "image": "python:3.12-slim", "digest":
"sha256:...", "mode": "isolated"}]}`.

- **Mode.** `isolated` images are for `docker-isolated` roles (hardened profile), `exposed` images for `docker-open`
  roles (standard profile, network). A role can only name images of the mode of its kind (400 otherwise).
- **Digest.** Optional. With one (or an image written `repo/name@sha256:...`) docker is asked for `image@digest`, so the
  content cannot move. Without one the entry is a bare tag, and the admin UI warns, because a tag can be repointed.
- **Role.** The `sandbox` key takes `images` (names from the list) and `defaultImage` (needed with several; with one it is
  the default). Chats get the default; users have no switch. A role with no images uses `sandbox.docker.image`, which
  ships pinned by digest.
- **Safe changes.** An image a role uses cannot be removed or changed to another mode. If the list still loses it (edited
  in the store), the chats of that role fail with an error instead of starting an image nobody allowed.
- A changed image recreates the container at its next start (the image is part of the container's config hash).

### Deleting a user: `UserLifecycle`

`UserLifecycle` holds named clean-up steps (`register(name, phase, step)`); `drop(userId)` runs them by phase: first
`REVOKE` (sign-in sessions revoked, running chats cancelled), then `DATA`, the user row (`ACCOUNT`, with the per-user
settings) last. A step that fails does not stop the others of its phase; later phases are skipped, so the user and
their login stay and the admin can retry (500; every step is idempotent). The result lists each step ok, failed or
skipped and is raised as the `AUDIT` event `user.delete.data` (`user.expire.data` for the sweep).

The steps: revoke `sessions`, `runs`, `oauth-logins`, `sandbox-stop`; data `sandbox`, `chats` (chats and history, uploaded files, chat
workspaces, sub-agent runs, the run state kept in the cluster), `skills`, `instructions`, `plugin-storage` (every plugin
and collection, the user's area), `tokens` (OAuth tokens, per-user provider keys, MCP sessions), `sign-in-locks`, `spend`,
`litellm-key` ([LiteLLM](litellm.md)), `flow-runs`, `rate-limits`; then `user`.

- `runs` cancels the user's runs on whichever node runs them and waits (up to 30 s) until none is left; a run still
  ending after that fails the step, so nothing is deleted under a run that still writes, and the delete can be retried.
- `oauth-logins` stops the user's logins in progress on every node (a token that arrives is not stored) and removes
  their handshakes, running slots and test-call counter from the cluster.
- `sandbox` (`RemoteExecSandboxExecutor.dropUser`) removes containers, the `jllm-<user>` volume, image records and images
  on the main docker host and on every host of the `web.dockerHosts` allowlist (and the hosts already used); then every
  snapshot of the user's workspace and of each of their chats with its step link (`workspace_snapshots`), whether or not a
  backup record names it and whatever sandbox the user's role has now, the quota flags, and the lease rows of their
  containers, whichever node holds them. A host that cannot be reached is skipped and named in the `sandbox.drop` event,
  so check it and repeat the delete when the host is back.
- `chats` first removes what the cluster keeps of each chat (`run:events:<chat>`, `run:deltas:<chat>`, the run base,
  record and workspace step, dialog and sub-agent copies, takeover marks); with the cluster backend down the step fails
  before the chat goes, and the delete can be retried. The sign-in locks, rate-limit and usage counters go with
  `sign-in-locks` and `rate-limits`. On a shared cluster no key of the user or of their chats is then left in Redis.
Not deleted: audit records and settings backups already taken (they age out with `jllm.backup.keep`); say so in the
privacy notice. Other parts attach their step to the same service (`services.lookup(UserLifecycle.class)`).

**Export.** `GET /api/admin/users/{id}/export` (Users tab, "Export data") returns a zip with one folder per section
(`registerExport(section, exporter)`) and a `manifest.json` listing the sections and any failure: `profile` (user and
settings; never the password hash), `chats` (metadata and messages), `files` (the chat workspaces, links skipped),
`skills`, `instructions`, `plugin-storage`, `tokens` (the names of the connections, never the secrets), `spend`,
`sandbox` (backup records; the snapshots are not copied). Audited as `user.export`. Take it before the delete for a
data-subject request.

#### Optional user expiry

A user can have an **expiry** (`expiresAt`, an ISO-8601 instant; empty by default, so a user never expires unless an admin
sets one). An admin sets or clears it in the Users tab (Expires column) or with `PUT /api/admin/users/{id}`
`{"expiresAt": "2027-01-31T12:00:00Z"}` (`null` or empty clears it; a bad value is 400). It is stored on the user (SQL
schema version 10, column `users.expires_at`; the file store keeps `expiresAt` in the user's JSON). A sweep
(`UserExpirySweep`, every `jllm.user-expiry-sweep-minutes`, default 5) removes the users whose expiry has passed through
the same path as the admin delete, `UserLifecycle.drop` (all the data of the user, the user row last). A user whose clean-up fails is kept and retried at the next sweep; the last admin is never swept; users without an
expiry are never touched. Each removal is audited as `user.expire` (actor `system`). With `jllm.cluster=redis` one node sweeps per period
(cluster lease `leader:user-expiry`, taken over by another node when its holder dies); with `memory` every instance
runs its own sweep, which is harmless (the delete is idempotent).

### Audit and metrics

There is no audit store. Each admin change to a role (scope, tools, permissions, policy, limits, images), the docker host
allowlist and a user's docker host, the allowed images, a user's role, expiry and scope pick, and each user deletion is
logged (logger `jllm.audit`) and raised to the harness hooks as `AUDIT` (`input`: `action`, `actor`, `target`, `detail`;
see [governance and audit](../enterprise/governance-and-audit.md)). Sandbox lifecycle events go the same way, with actor
`system` and action `sandbox.start`, `sandbox.stop`, `sandbox.backup`, `sandbox.remove`, `sandbox.drop` and
`sandbox.sweep`. `HarnessMetrics.sandboxEvent(action)` counts them (backups and sweeps included) and
`sandboxContainers(perHost)` reports how many containers the node tracks on each docker host after each event (a host
whose containers are all gone counts 0). With `jllm-micrometer-spring-starter` they are the counter
`jllm.sandbox.events` (tag `action`) and the gauge `jllm.sandbox.containers` (tag `host`, `default` for the main host);
each node reports its own. Snapshots are measured too: `jllm.snapshot.size`, `jllm.snapshot.added`,
`jllm.snapshot.duration` (tag `reason`) and `jllm.snapshot.lag` (tag `outcome`: how long a workspace had changes no
snapshot held, at each attempt) ([Observability](../enterprise/observability.md)). A refused change is not
audited, and a failing hook never fails the change.

The CLI raises no sandbox lifecycle events (no audit entry, no counters): a documented limit, as the value for a
single-user CLI is low. Only the web does.

### Cleaning

CLI. Project files and `.jllm` are never removed.

| | |
|---|---|
| `--sandbox-clean` | remove the container of the startup directory, print what was removed, exit |
| `--sandbox-clean-all` | remove every `jllm.kind=cli` container |
| `/sandbox clean` | remove the container of the current session's directory; the next command makes a new one (remote docker: backs up first) |
| `/sandbox backup` | download the container's workspace into the project directory now (remote docker) |

### Notes

- `grep` uses the daemon's regular expressions (Python `re`), not Java's; they agree on ordinary patterns.
- Checkpoints (`/undo`) work, but are kept inside the container under `/workspace/.jllm/checkpoints`, so they live
  and die with it. In the web, deleting the chat removes them.
- Paths shown to the model are container paths (`/workspace/...`); `/where` shows them too.
- Command output beyond 50 KB goes to `bash-N.log` in the agent's scratch directory inside the container, capped like
  the local log (the request's `logMaxBytes`, else `JLLM_LOG_MAX_BYTES`, default 50 KB).

### The daemon

All endpoints require the token; the body of a request without it is never read (empty `401`, connection closed), and
a body over 256 MB is refused with `413` before it is read. Paths are jailed to the root (symlinks resolved); `root=workspace` (default) or
`root=scratch` selects `/workspace` or the scratchpad. With the request header `X-Jllm-Chat: <chatId>` both roots are the
chat's: `/workspace/<chatId>` and its `.jllm/scratchpad` (user-scope containers). The id must match `[A-Za-z0-9._-]{1,64}`.
The daemon gets `JLLM_EXTERNAL_LINKS` (`none`, `read` or `readwrite`, default `none`) at container creation: what a link that leaves the workspace does, as `files.externalLinks` does on the host (the CLI passes its setting; the web app always passes `none`). `read` lets reads, `glob` and `grep` follow it and refuses writes, moves and deletes through it with a message naming `files.externalLinks`; `readwrite` follows it for both. A recursive delete never follows a link. A change recreates the container.

| Endpoint | Does |
|---|---|
| `GET /health` | readiness |
| `POST /exec` `{command, cwd, timeoutSeconds, logDir, logMaxBytes}` | runs `sh -c` in its own process group, returns `{id}` |
| `GET /exec/{id}?wait=N` | `{running:true}`, or once the shell exited `{stdout (last 50 KB), exitCode, timedOut, omittedLines, logPath}` |
| `DELETE /exec/{id}` | kills the process group (background jobs included) and forgets the command |
| `GET /file?path&offset&limit` | raw bytes |
| `PUT /file?path&append` | writes the body, creating parent directories |
| `DELETE /file?path` | deletes a file or a tree (not the root) |
| `POST /mkdir?path`, `POST /move?from&to` | create a directory, rename (409 if the target exists) |
| `GET /stat?path` | `{exists, type, size, mtime, mode}` |
| `GET /glob?pattern` | matching files, one per line |
| `POST /grep` `{pattern, path, glob}` | raw `path:line:text` |
| `GET /list?path&long&all&format=json` | like `ls -p`: sorted, trailing `/` on directories; `long=1` is the `ls -l` form; `all=1` includes dotfiles; capped at 1000 entries with a `... N more` line |
| `GET /tree?path&depth` | capped recursive tree, symlinks not followed |
| `GET /download?path` | raw bytes |
| `GET /backup` | zip of the whole workspace, without `.jllm/scratchpad` (and `.jllm/history`, which is never in the container) |
| `POST /setup` | extracts the zip in the body into the workspace, overwriting |

A real-container integration test, `DockerWslIntegrationTest`, runs only on request, e.g. against the docker of a WSL
distribution: `mvn test -DargLine="-Djllm.it.wsl=Ubuntu"`. It uses remote mode (Windows paths cannot be bind-mounted into
WSL's docker) and removes the containers it creates.

The Python tests (`python -m unittest libs/core/jllm-harness-sandbox-docker/src/test/python/test_sandbox_agent.py`) cover the token, the
environment, execution, the jail and the endpoints; they need `python` and `sh`.

### Web application: file explorer

The existing `/api/chat/{chatId}/fs` endpoints work with both runners; with the container runner they proxy to the daemon,
because the files are not on the host.

| Endpoint | Notes |
|---|---|
| `GET /fs` | list a directory; `root=workspace\|scratch` (scratch: container runner only) |
| `GET /fs/content`, `GET /fs/download` | read; download of a directory is a zip |
| `GET /fs/glob?pattern=` | container runner only |
| `GET /fs/tree?depth=` | container runner only |
| `PUT /fs/content`, `POST /fs`, `POST /fs/upload`, `POST /fs/rename`, `DELETE /fs` | writes, executed in the container |

`.jllm` stays hidden in the workspace root.

## The JavaScript sandbox: `run_js`

Provided by the optional `jllm-js` plugin ([JS guide](js.md)). It is always present, with every runner and layout: it is
not a runner and not an alternative way to run `bash`. The script is not a process and has no shell, file system or
network of its own. It runs in an embedded GraalJS engine and its only view of the world is the harness tools, exposed as
`tools.<name>({...})` and gated exactly like a call from the model.

| Profile | Isolation | Limits enforced by |
|---|---|---|
| `constrained` | GraalJS in the JVM, constrained sandbox policy, heap shared with the host | engine limits where the runtime has them, else a statement limit and a memory watchdog |
| `isolated` / `untrusted` | GraalJS in a native isolate with its own heap (Linux amd64/aarch64, macOS aarch64, Windows amd64) | the engine: isolate memory, heap, CPU time, stack frames, AST depth |

- `engine: isolated` is the default and never downgrades: without an isolate (jar of the platform missing: GraalJS throws
  `IllegalArgumentException: No native isolate library is available for the requested language(s) [js]`) the tool is disabled
  with a reason naming the artifact of the edition. `constrained` must be asked for by name and is no boundary.
- No `require`, `fetch`, `Java`, processes, threads or environment. A fresh context per run; nothing survives it.
- File tools called from a script use a jail of their own, taken from the layout: the chat work dir (web), or the agent's
  scratchpad (CLI, also with the container runner through `ScratchJailBackend`). `fileJail: false` gives scripts the
  model's own root.
- It may optionally use the container runner as its storage (can, not must): the jail then sits on the container
  workspace, with the same key and work dir as the container scope above; otherwise it stays on the host directory. `/status`
  reports which.
- The jail root is checked against the layout with the container runner (`SandboxScopeProfileTest`): CLI (shared project
  directory) it is the agent's scratch directory in the container, the same path `displayPath` gives; web it is the chat's
  own work dir (`/workspace`, or `/workspace/<chatId>` in `user` scope, so a script cannot reach a sibling chat through the
  file tools). The tool calls of a script go through the chat's runner (`RunJsTool.run` calls the catalog with the chat's
  context), never a runner of their own; there is no setting for it.
- Limits: per-call and total wall time, tool calls per script, concurrent runs, heap, isolate memory, allocation budget.
- GraalJS is not shipped in the jars; it is fetched by `dev/setup` / `fetch-graaljs` into `lib-ext/`. Without it the
  plugin registers nothing and `run_js` is absent.

It does not remove `bash`: a role that has `bash` still has the host (local runner) or the container. A role with `run_js`
and no `bash` never touches the host shell, whatever the runner is: that is the no-host profile, for untrusted input where
the model only needs to scrape or transform data. The host shell is a way out of the JS sandbox's guarantees.

## Container networks

Containers of the standard profile (and hardened ones granted a network) each get a bridge network of their own, named
like the container: one per chat (`chat` scope) or one per user (`user` scope), created before the container and removed
with it. Containers of different users or chats cannot reach each other; the default Docker bridge is never used. Hardened
containers without a network keep `--network none`. `sandbox.docker.cleanup.maxWorkspaceBytes` defaults to 1 GiB (`0` = no
limit, but a backup download is still capped at 1 GiB); daemon answers are size-capped.

## Which one to use

- Your own project, trusted model and input: `CwdLayout` with the local runner (CLI default).
- Many chats that should not mix files: `ChatDirLayout` (web default).
- Untrusted input, shared hosts or unattended `auto` mode: the container runner (`sandbox.backend: docker` in the CLI; on
  the web `docker-isolated` for the role), `hardened` profile for temporary users.
- A web role that should only chat, search and run `run_js`: leave its sandbox at `none`.
- Installed tools that must persist across a user's chats: `user` scope (trusted chats only); otherwise `chat` scope.
- Untrusted input where the model only needs to scrape or transform data: `run_js` without `bash` (the scripts have no
  host access of their own and no container is needed; they can still call the other tools the role grants).

Permission rules (`deny`, `ask`, `allow` on `bash(...)`) are a guard rail, not a boundary: quoting, variables or
`python -c` bypass a regex. Only a container limits what a command can do.

See [EXTENDING §9](extending.md#9-sandbox) for the interface and how to write a custom executor.
