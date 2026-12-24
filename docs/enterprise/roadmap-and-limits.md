# Roadmap and limits

> **Terms.** An *identity provider* is the OIDC sign-in service (`jllm.auth.oidc.*`, one in the web app). A *model provider* is an LLM endpoint from the `providers` settings. Each mention below says which one it means.

## Known limits today

| Area | Limit |
|---|---|
| Identity | no native SAML: a SAML-only IdP is reached through a broker (Keycloak or similar) that speaks OIDC to jllm; IdP group to role mapping (off by default) applies at sign-in only, from the ID token only (no Graph or userinfo call); no SCIM ([Identity and access](identity-and-access.md), [IdP role mapping](idp-role-mapping.md)) |
| Web application | one OpenID Connect identity provider (`jllm.auth.oidc.*`, used in `oidc` or `both` mode; no second identity provider, no per-identity-provider settings); no TLS termination; run behind a proxy. Rate limits: the sign-in lockout; per signed-in user, the `limits` of their role ([Per-role limits](role-limits.md): `requestsPerMinute` on every authenticated `/api/**` call except the open ones such as the health probes, `runsPerHour` and `concurrentRuns` on chat turns and flow runs, `toolCallsPerDay`, `sandboxMinutesPerDay` on `bash`, `uploadBytesPerDay` on files API uploads, `chats` on chat create; every key off by default); per client address, `jllm.web.rateLimit.anonymousPerMinute` on the sign-in endpoints only (`/api/login`, the OpenID Connect login and callback, the OAuth callback; off by default). No per-address limit on other unauthenticated requests (static files, open paths) |
| Deployment | several web nodes on the SQL store with `jllm.cluster=redis` serve the same users without sticky sessions: any node serves any chat, a run executes on the node that took its lease and is streamed, cancelled, steered and approved from every node, a run whose node dies goes on on another node from its last finished step, and the sandbox containers are shared through their leases ([Deployment](deployment.md), [Sandboxes](../guides/sandbox.md#several-web-nodes)). Per node by design: the exec tunnel of a container without network, `execution.serializeRuns` and `maxParallel`, the last-seen time of a user; the `shared-local` sandbox keeps its files on one node. Redis high availability is the operator's choice. A node cut off from Redis for longer than the 5-second run lease keeps running its turn while another node takes the run over, so both may run tools for the same turn until the first reaches Redis again; the chat's version check keeps the first of the two history saves and refuses the other (either node may be first), but the stale node's tool effects are not fenced or undone ([Deployment](deployment.md#state-and-scaling)). Tested with three nodes on one machine, nodes killed, PostgreSQL, the snapshot store and one node's Redis link cut on purpose (`test/stack/cluster_nodes.py`); not load-tested at larger scale |
| Stores | memory and files in the library; `jllm-web` ships SQL stores (SQLite, MySQL, PostgreSQL); no importer of an existing `webauth/` folder; file mode is one instance only |
| Backup | built in: `jllm-web-backup` backs up settings, users, roles, skills, plugin storage and, opt-in, secrets (passphrase), chats and files (workspaces, uploads, the newest Docker sandbox workspace snapshots) into one archive with a checksum per entry; restore has a dry run, a maintenance mode, a rollback point and an audit trail; an archive restores only into the store kind it was taken from (file or SQL); schedule, keep and directory are settings ([Backup and restore](backup-and-restore.md)). Not a database backup: the restore is not one transaction, and a database server failure needs the database's own backup. Automated tests run the backup and restore on the file, SQLite, PostgreSQL and MySQL stores (PostgreSQL and MySQL in Testcontainers, in the normal build when a Docker daemon answers): round trip into an empty instance, restore over changes made after the backup, refusals, rollback after a failure. A real Docker daemon for the sandbox workspace snapshots is covered by the disaster recovery drill (`test/stack/dr_drill.py`, PostgreSQL) and the manual restore exercise ([Disaster recovery](disaster-recovery.md)). Docker sandbox containers also have their own backup (`cleanup.action` `backup-remove`, or on demand): a workspace snapshot plus a `docker commit` image tagged per generation, the record written last, older images pruned by `cleanup.keepImages` ([sandbox guide](../guides/sandbox.md#clean-up-policy-and-backups)) |
| User removal | deleting a user (and the expiry sweep) runs the `UserLifecycle` steps in order: sessions revoked and runs cancelled, then chats with history, uploaded files and workspaces, skills, instructions, plugin storage, OAuth and per-user provider tokens, sandbox containers, volumes, workspace snapshots and backup records on every allowlisted docker host, spend, the LiteLLM key, flow runs, rate-limit counters, and the user row with their settings last. Each step is idempotent, a failure keeps the user for a retry, and the result is raised as `AUDIT` (`user.delete.data`). Audit records and settings backups are not deleted. An administrator can export the data of one user as a zip first (`GET /api/admin/users/{id}/export`) ([sandbox guide](../guides/sandbox.md#deleting-a-user-userlifecycle)) |
| Network guard | `web.blockLocalHost` / `web.blockExtraAddresses` cover only `web_fetch` and `web_download` (checked address pinned for the connection); MCP, REST, OIDC and model traffic is not guarded (use an egress proxy); `curl` in `bash` is not guarded by the fetch guard: when `blockLocalHost` or `blockExtraAddresses` is set, a best-effort check refuses shell command lines that name a blocked address (URLs, IP literals, host operands of `curl`, `wget`, `ssh` and similar), but a script or a DNS name built at run time gets past it, so firewall the sandbox network for `docker-open` and for `docker-isolated` with network granted. If another `InetAddressResolverProvider` is installed in the JVM the pin is off and a warning is logged. The remote Docker daemon is served over TLS with a pinned self-signed certificate (or your own) unless `sandbox.docker.allowInsecure=true`; there is no mutual TLS (token + pinned certificate + `allowedClients` IP filtering); a plain `tcp://` `DOCKER_HOST` is refused unless `allowInsecure=true`; the in-container daemon of a local Docker speaks plain HTTP on loopback only; Docker API credentials give control of every sandbox host they reach and all users' containers there |
| Integrations | Spring Boot starters for the web API (`jllm-web-spring-starter`), the harness alone (`jllm-harness-spring-starter`), Micrometer (`jllm-micrometer-spring-starter`) and OpenTelemetry (`jllm-otel-spring-starter`) ([Spring Boot](../getting-started/spring-boot.md)); no messaging-app gateway |
| Model credentials | a global key, or each user's own key or OAuth login, per model provider, plus a shared OAuth login or service token ([Provider authentication](../guides/provider-auth.md)); the shared OAuth login cannot be limited to chosen users or roles; no OAuth login for a vendor subscription. Per-user model limits (budget, requests and tokens per minute, models) exist only through a LiteLLM proxy that makes one key per user ([LiteLLM](../guides/litellm.md), [per-role limits](role-limits.md)); without it only the estimated `cost-budget` applies; no token cap per user or role |
| Model input | text only: no image input in the model clients |
| Flows | the `who` label of a question is shown, not enforced; agent-level model overrides are not pinned on resume |
| Isolation | the web gives a role no sandbox by default (no files, no shell); the `shared-local` sandbox is confined only on Linux with `bwrap`; on the CLI, MCP stdio servers run as the JVM user (the web ignores them) |
| Docker sandbox | per-role limits and clean-up policy and a per-user docker host (admin allowlist) exist; the workspace quota is checked at backup and by the sweep, not enforced by the volume; the orphan sweep covers the main host and every allowlist host, one node per host; allowed images per role (admin list, digest optional, a bare tag is warned about) and a default image pinned by digest; rootless Docker is a deployment requirement; the roles allow scopes (a user picks when several), a scope change migrates the workspaces (only files kept; a workspace over the new quota is flagged, writes are not blocked) and a role may grant its users the download of their own workspace zip; shell-change undo works only on host work dirs, not inside Docker ([Sandbox](../guides/sandbox.md)) |
| Verification drift | the frozen verification config and its drift report are wired in the CLI only, not in `jllm-web` |
| Path jail | on Windows, and on file systems without secure directory streams, a junction swapped in between check and use is a residual race (accepted: creating one needs a host shell, which has no jail); the shell tools are not covered ([tools guide](../guides/tools.md#links-that-leave-the-work-dir-filesexternallinks)) |
| `run_js` | the limits are guesses to tune with eval data (`maxInnerCalls` 200, `loop.innerCallsPerTurn` 10); GraalJS is not shipped in the jars and must be fetched ([JS guide](../guides/js.md)) |
| Assurance | no external security audit, no certification ([security model](security-model.md#6-what-it-does-not-cover)) |

## Future work

Features jllm does not have yet, taken from the gaps in [HARNESSES-COMPARE](../comparisons/harnesses-compare.md). Nothing here is
scheduled. Each item says what it is and how it could fit the harness. Model streaming, stuck detection,
verify-on-stop, plan-first mode, structured completion results, opt-in shell-change undo and tracing
(`jllm-trace`, `jllm-otel`, `jllm-micrometer`) are implemented (see [HISTORY](../reference/history.md#12-loop-guards-and-streaming)).

## Messaging gateway (chat apps)

Talk to the agent from Telegram, Discord, Slack, WhatsApp and similar apps instead of the terminal or the web chat
(Hermes Agent has this).

- The relay is small with the existing API: map a chat-app conversation to a `chatId` (`sessions().create`), call
  `subscribe` and `start`, and send the answer back on `run_finished`. Lines starting with `/` can go through
  `SlashCommands`.
- The work is in the rest: approvals need a chat-side prompt (buttons, or a yes/no reply) that ends in
  `resolveApproval`; only allow-listed users may talk to it, because they run tools on the host; long answers must be
  split to the app's message limit; messages sent during a run go to `steer` or `followUp`.
- Best as a separate module (for example `jllm-gateway`), so the harness keeps no chat-app SDKs.

## Model provider subscription logins

Log in to a model provider with a subscription account instead of an API key (Pi, OpenCode, Qwen Code and Hermes Agent
do). Per-user keys and generic OAuth per model provider exist ([Provider authentication](../guides/provider-auth.md)); a login for a specific vendor's subscription is separate work. jllm has the generic OAuth utilities, MCP, REST API and model provider OAuth (per user or shared), the `TokenStore` (file or OS secret store) and `/login`, but no vendor-specific subscription login.

- Implement `OAuthLogin` per model provider, discovered through `ServiceLoader` as now, and let a model provider entry in the
  settings use the stored token instead of `apiKey`, refreshing it when it expires.
- Each model provider has its own flow (device code or browser redirect) and its own terms of use for third-party clients;
  check both before building one.

## Browser automation

A tool group that drives a real browser: open pages, click, fill forms, read the rendered page, take screenshots
(Hermes Agent has this). Today there are `web_fetch` and `web_search` only, which do not run JavaScript.

- Ship it as an optional tool set (`HarnessToolSet`) backed by a browser driver, for example Playwright, so the core
  keeps its small dependency list.
- It should run inside the sandbox, not on the host browser profile.
- Pages are outside content: the output must go through the existing output sanitizer and taint gating, and
  state-changing actions (click, submit) need approval like other non-read-only tools.
- Screenshots need image input in the model clients, which is also missing.

## Custom prompt templates

User-defined commands such as `/review src/Foo.java`, stored as markdown files with placeholders (`$1`, `$@`), as in
Pi, OpenCode and Qwen Code. Today only Java plugins can add slash commands (`SlashCommands.register`).

- Load `*.md` files from a settings-defined directory (user and project level) and register each as a command with the
  file name as its name and the first line as its description.
- Expand `$1`, `$2`, `$@` from the typed arguments and send the result to the model as the user message.
- Reuse the same lookup rules and name-clash check that skills and plugin commands already use.
