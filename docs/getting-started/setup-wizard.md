# Guided setup (jllm-setup)

`jllm-setup` is a separate program that writes the jllm configuration for you: model providers, plugins, REST APIs and
MCP servers, the Docker image catalog, roles and users. It starts a small HTTP server on `127.0.0.1`, opens the default
browser on it, and at the end shows the command that starts jllm-web or jllm-cli on what it wrote. It is not part of
the CLI or web jars and is never published to Maven Central: it ships only in the release zip (`jllm-setup.jar`) and as
a separate file of each release.

## Start

From the release zip, after `setup.sh` / `setup.ps1` (which offer to start it at the end; `--no-wizard` / `-NoWizard`
skips the question):

```sh
./run-setup.sh          # run-setup.cmd on Windows
```

From a source checkout:

```sh
wizards/run-setup.sh            # .\wizards\run-setup.ps1 on Windows: builds when needed, then starts
```

or by hand:

```sh
mvn -pl wizards/jllm-setup -am package
java -jar wizards/jllm-setup/target/jllm-setup-<version>.jar
```

SQL stores: the SQLite driver is inside the jar. The MySQL and PostgreSQL drivers are never bundled (MySQL is GPL):
`setup` or `fetch-sql-driver` downloads them into `lib-ext/`, and `run-setup` puts `lib-ext/*` on the class path. From
source, add the driver jar yourself: `java -cp "jllm-setup.jar:<driver>.jar" org.kendar.llm.setup.SetupMain`.

| Option | Effect |
|---|---|
| `--no-browser` | do not open a browser; open the printed address yourself (headless or SSH) |
| `--draft-dir DIR` | where the draft is kept (default: the one of the last run, else `~/.jllm-setup`) |

## setup.json

What jllm's own settings do not hold is kept in `setup.json` next to the setup jar (in the release, the folder with
`jllm-web.jar` and `jllm-cli.jar`), so each installation remembers its own: the draft folder, the group 0 choices
(interface, store target, level, auth mode, OIDC issuer / client id / public URL), the plugin folder, the chosen jars,
the run options of group 8 (port, `--small-model`, `--trust-project`) and the JDBC URL of the last SQL apply (never user
or password). The wizard starts from these values, also after choosing a new start source.

A path inside the folder of `setup.json` is written relative to it, so the release folder can be moved; a relative path
in the file is read against that folder, any other path is kept as written. When the jar folder is not writable (a
read-only installation) or the setup runs from a classes folder, `setup.json` goes into `~/.jllm-setup` instead. The
startup log prints where it is.

The printed address carries a random token (`#token=...`) created at each start: every API call must present it, so
other local pages cannot drive the wizard. The server is never reachable from the network. Stop it with Ctrl+C.

## Steps

| Group | What | Web | CLI |
|---|---|---|---|
| 0. Start | start source, store, interface, security level, sandbox cleanup, auth mode | yes | yes |
| 1. Models | providers (several, one default), each with a connection test | yes | yes |
| 2. Plugins | plugins found in the plugin folder you pick, global skills | yes | yes |
| 3. APIs and MCP | OpenAPI URLs and MCP servers, each with a reachability test | yes | yes |
| 4. Image catalog | the Docker images roles may use (name, reference, digest, mode) | yes | no |
| 5. Roles | tool patterns, sandbox kind, cost budget and rate/usage limits per role | loop | one `default` role |
| 6. Users | name, role, expiry, password (empty is refused) | yes | no |
| 7. Review and apply | diff against the current configuration, confirm settings weaker than the level, write | yes | yes |
| 8. Run command | the `java -jar ...` command composed from the choices | yes | yes |

Start sources: the last wizard draft, a `.jllm` directory (project `./.jllm` or `~/.jllm`), a SQL store (JDBC URL),
empty, or one of the ready-made setups below. Choosing a different source than the current draft backs the draft up
first.

Ready-made setups: jllm runs on the host (not in a container), `run_js` runs in process (GraalJS), the store is the last
folder chosen (else the project `./.jllm`). Each step can be changed afterwards.

| Setup | Level | What it sets |
|---|---|---|
| Command line, fully open | quick | `sandbox.backend: local`, every tool, `js` plugin |
| Command line, `run_js` cage in process | standard | `js` plugin; `permissions.deny: ["^(?!run_js$).*"]`: every tool but `run_js` is hidden and denied, also the calls a script makes |
| Web, fully open | quick | roles `developer` (every tool, `shared-local` sandbox with network) and `guest` (`run_js` only); off Linux the run command adds `--jllm.web.allow-missing-bwrap=true`, so `developer` commands run unconfined as the server user |
| Web, hardened without AppArmor | hardened | the hardened settings (no `apparmorProfile`); roles `developer` (every tool, `docker-isolated`, network `none`, scope `chat`: needs Docker) and `guest` (`run_js` only) |

Both web setups use password sign-in and create the users `admin` / `admin123`, `developer` / `developer123` and
`guest` / `guest123`. They are demo passwords: change them before anyone else can reach the server.

Every change is saved to the draft at once, so closing the browser loses nothing; reopening offers to resume. Nothing
outside the draft folder is written before the review in group 7 is confirmed.

## Security level

| Level | Means |
|---|---|
| Quick start | testing only; the review asks to confirm the level |
| Standard | as quick start, and the review flags every setting weaker than jllm's defaults |
| Hardened | web only: fills what the draft leaves empty with the settings of [Hardened configuration](../enterprise/hardened-config.md) |

The level sets defaults only: a role can still pick any sandbox kind, and the review asks to confirm each weaker choice.

## What apply writes

| Target | Written |
|---|---|
| CLI | `<store>/settings.json` |
| Web, files | `<store>/webauth/`: `stored-settings.json`, `permissions/`, `users/`, `global-skills/` |
| Web, SQL | the SQL store |

The target ends up holding exactly the draft's settings, roles and users. Before replacing anything, apply validates the
staged result with jllm's own readers and backs up the previous state in the draft folder: `backups/apply-<time>` for
files, `backups/sql-<time>` for a SQL export, which is restored if the write fails. The draft is kept for the next run.

Secrets: provider keys are only ever written as `${ENV_VAR}` references (export the real value outside jllm), API and
MCP OAuth tokens go through jllm's token store at the first sign-in, and the SQL password is never written to the draft
or the run command.

## Run command

Group 8 composes the start command: the web one passes `--jllm.webauth-dir`, `--jllm.plugin-dir`, the auth mode and, for
SQL, `jllm.sql.url` with `jllm.sql.seed=false`; the CLI one passes `--plugin-dir` and the chosen flags. Pick the jars
with Browse (kept in `setup.json`), or the wizard looks for `jllm-web.jar` / `jllm-cli.jar` (release) or
`jllm-web-*.jar` / `jllm-cli-*.jar` under `<name>/target`, in the folder it runs in, then next to `setup.json`. A jar
found this way is not saved, so a newer build is picked up at the next run.

When a `lib-ext/` folder sits next to the chosen jar (the release layout), the command loads GraalJS from it, so
`run_js` works: the web one with `-Dloader.path=lib-ext` (plus `lib-ext/sql`, the SQL store jars, for a SQL target; the
MySQL / PostgreSQL drivers fetched into `lib-ext/` are found there too), the CLI one with `-cp jllm-cli.jar:lib-ext/*`.
Both pass `-Djllm.graal.dir`. The Redis cluster (`lib-ext/cluster`) is never added: a single instance needs none.
Without `lib-ext/` the command is a plain `java -jar` and `run_js` stays off.

Off Linux, when a role uses the `shared-local` sandbox, the web command adds `--jllm.web.allow-missing-bwrap=true`
(there is no `bwrap`: the role's commands run unconfined as the server user).

Next to the command, the step offers a zip built from the draft as apply writes it, with start scripts (`.sh`, `.ps1`):

- Command line: `jllm-cli/settings.json` and scripts that pass it with `--settings` from their own folder.
- Web: `jllm-web-<db>/jllm-<db>.sql` for SQLite, MySQL 8+ or PostgreSQL, and scripts that start jllm-web on the SQL
  store (`--jllm.store=sql --jllm.sql.seed=false`). The SQL script creates the jllm tables in a new, empty database
  and fills them with the settings, roles, users and global skills. Set `JLLM_SQL_URL`, `JLLM_SQL_USER` and
  `JLLM_SQL_PASSWORD` before starting. The script holds password hashes: keep it private.

## Not covered

Editing flows, downloading plugins, remote access to the wizard, and administration beyond the first setup (use the
admin screens of jllm-web for that).

## Security notes

Every production setup passes through the wizard, so it was audited as part of the security boundary (December 2026).
What was checked, what changed, and what stays as it is.

### Checked, no change needed

- **HTTP server**: bound to the loopback address only; every `/api/` call needs the per-start token (32 random bytes,
  compared in constant time); the page and its scripts need no token and hold no data. Requests whose `Host` is not
  `127.0.0.1:<port>` or `localhost:<port>` are refused, which blocks DNS rebinding. There is no CORS answer and the
  token travels in a custom header, so another page in the browser can neither read an answer nor send an authorized
  call; there is no WebSocket. The page drops the token from the address bar at load. Bodies are capped at 1 MiB,
  answers carry `no-store`, `nosniff` and a `default-src 'self'` CSP, and the page builds its DOM without `innerHTML`.
- **Requests run one at a time** (one server thread, and the draft service is synchronized), so apply, review and
  edits cannot interleave.
- **Names that become file names** (users, roles, skills, plugin ids) are checked against the same patterns jllm uses,
  and the jllm repositories check them again when they write.
- **Apply**: staged in a folder next to the target, validated with jllm's own readers, live files moved to
  `backups/apply-<time>` and moved back when a step fails; the SQL target is exported first and restored from that
  export when the write fails. Draft files are written to a temporary file and renamed.
- **SQL script of the bundle**: table and column names come from jllm's schema, values are quoted literals (`''`, and
  `\` doubled for MySQL); nothing typed in the wizard is concatenated into SQL.
- **Docker check**: runs `docker info` and `docker manifest inspect <reference>` as an argument list (no shell), and the
  reference must start with a letter or digit, so it cannot be read as an option.
- **Secrets**: provider keys, header and OAuth secrets must be `${ENV_VAR}` references; the connection test's typed key
  is never stored; the SQL user and password are never written; answers mask literal secrets.

### Fixed

| Severity | Finding | Fix |
|---|---|---|
| Medium | The OpenAPI check sent the API's headers (keys) to every host a `$ref` of the document pointed to | headers go only to the scheme, host and port of the document address (of `baseUrl` for a file) |
| Medium | The hardened review did not list Docker values set weaker than the guide (`scope`, `network`, `user` root, `pidsLimit`, `memory`, `cpus`), a role whose containers get a network or whose users may choose scope `user`, nor users still on a demo or default password | listed, each needs a confirmation |
| Medium | Windows PowerShell split `-Dloader.path=...` and `-Djllm.graal.dir=...` at the dot, so the `.ps1` script (and the command pasted into PowerShell) did not start jllm; typographic quotes ended a quoted value early | such arguments are quoted; every PowerShell quote form is doubled |
| Low | A line break in a value written into a start script (a note naming a jar path, an OIDC client id) ended the comment or the command and started a new one; a `"` broke the `.bat` quoting | line breaks are removed from comments; a value with a control character or `"` is refused |
| Low | A jar found by name next to the setup (`jllm-web-*.jar`) could carry shell syntax in its file name into the command | only `<name>.jar` and `<name>-<version>.jar` with letters, digits and `._+-` are picked up |
| Low | The OIDC client id was not checked | 1 to 255 of letters, digits and `._~:@/+=-` |
| Low | The JDBC URL kept in `setup.json` and in the command kept MySQL passwords given as `user:password@`, `password1=` to `password3=` or `(password=...)` | removed like `password=` |
| Low | A literal secret outside the provider, MCP and REST lists (for example `sandbox.docker.trustStorePassword`) was not listed by the review | every section is scanned |
| Low | An invalid path (a NUL character) closed the connection without an answer | answered 400; any other unexpected error 500 |
| Low | The draft folder, which holds password hashes and backups, was created world-readable under a default umask | created owner-only (`rwx------`) where the file system has POSIX permissions |

### Remaining (accepted or outside the wizard)

- **Local administrator tool**: whoever holds the token can list folders, read files it names (skills, prompt files,
  OpenAPI files), run an MCP command for its check, and reach any address with the connection tests (with the wizard's
  environment expanded into `${VAR}` references). That is the job of the tool; keep the token private, and do not run
  the MCP check of a draft started from a `.jllm` folder you do not trust.
- **The windows command shown for copying** is one line for both cmd and PowerShell: a value the administrator types
  with `$` or `%` in it is read by the shell it is pasted into. The downloaded `.sh`, `.bat` and `.ps1` scripts quote it.
- **SQL apply is not one transaction**: a failed write is undone by writing back the export taken just before.
- **The draft folder on Windows** keeps the inherited permissions of the user profile.
- **Not set by the wizard**: the `application.properties` values of [Hardened configuration](../enterprise/hardened-config.md)
  (`server.address`, `jllm.web.use-real-password`, `jllm.admin.provider-env-allow`, ...), the hardened `permissions.deny`
  rules once removed by hand (they are guard rails, filled again when group 0 is saved), and `allowList` / `denyList` on
  every MCP server and REST API.
- **jllm itself** reads an OpenAPI document of a REST API with its headers on every `$ref` host as well (the wizard's
  check no longer does); a document under the API owner's control is assumed.
