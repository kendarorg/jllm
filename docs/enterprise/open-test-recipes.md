# Open test recipes: the `trial` role

For a public instance where users are not known in advance: sign-in through an identity provider only, a `trial` role
that gets little, and a sandbox that can be given to strangers. The role is called `trial` here; any name works. Every
setting below exists in the code; the gaps are listed where they matter and in [Gaps](#gaps). This is a recipe, not a
declaration that the open test is ready: the LiteLLM budgets, the legal text (written by humans) and an external test
are separate open items.

## OIDC-only entry into a `trial` role

```properties
jllm.web.public-url=https://trial.example.com
jllm.auth.mode=oidc                        # /api/login answers 404: no password sign-in
jllm.auth.oidc.issuer=https://accounts.google.com
jllm.auth.oidc.client-id=...
jllm.auth.oidc.client-secret=env:JLLM_OIDC_SECRET
jllm.auth.oidc.auto-provision=true         # an unknown user is created at first sign-in
jllm.auth.oidc.default-role=trial          # the role must exist: the start fails otherwise
jllm.auth.oidc.allowed-domains=            # empty = any verified email
jllm.auth.oidc.max-users=500               # cap on total users: auto-provision is refused above it (0 = no cap, the default)
jllm.auth.oidc.expires-after-days=30       # an auto-provisioned user expires after 30 days (0 = never, the default)
jllm.web.abuseContact=abuse@example.com   # "Report abuse" link in the footer (https:, mailto: or an email address)
jllm.sql.seed=false                        # no seeded users with password = name
jllm.web.use-real-password=true
jllm.web.rateLimit.anonymousPerMinute=30   # per address, on the sign-in endpoints
```

What the code does, by reading it:

- **Verified emails only.** A first sign-in (no link yet) is refused with `email_not_verified` when the ID token does not
  carry `email_verified: true`; the same check guards both linking to an existing user and auto-provision. After that the
  user is found by `issuer#sub`, not by email. An existing account is linked by email only if exactly one unlinked user has
  it, and never an `admin` or an `unattended`-role account.
- **Provider.** One OIDC provider with discovery and an ID token (Google works as the README's example). GitHub does not
  issue ID tokens; reach it through a broker (Keycloak can broker GitHub: not tested with jllm). Several providers need a
  broker too ([Authentication and authorization](authn-and-authz.md#saml-through-a-broker) for the broker pattern).
- **No default password gets in:** with mode `oidc` there is no password sign-in, and `jllm.sql.seed=false` plus
  `use-real-password=true` leave no default credential behind.
- **The admin account.** In mode `oidc` a user can sign in only through the IdP, so an admin needs an `externalId`
  (`issuer#sub`) or must be created through the IdP. I found no admin API that sets the `externalId` of a user, and an
  admin is never linked by email. Options: set `externalId` in the user's row or file in the store; or let the
  [role mapping](idp-role-mapping.md) grant `admin` to one IdP group (`allow-admin=true`: protect that group and its
  members with MFA at the IdP); or run mode `both`, which keeps `/api/login` open on the public instance (rate limited,
  locked after 3 failures, but reachable).
- **Role by group, if wanted:** [IdP role mapping](idp-role-mapping.md) can give some users a better role; keep
  `allow-admin=false`.
- **Rate limits per role** on `trial`: `limits` ([Per-role limits](role-limits.md)): `requestsPerMinute`, `runsPerHour`,
  `concurrentRuns`, `toolCallsPerDay`, `sandboxMinutesPerDay`, `uploadBytesPerDay`, `chats`. Model spend: the `litellm`
  role setting ([LiteLLM](../guides/litellm.md)).
- **Expiry and cleanup.** A user can expire (`expiresAt`, set per user by an admin, swept every
  `jllm.user-expiry-sweep-minutes`, deleting all data). With `jllm.auth.oidc.expires-after-days` an auto-provisioned user
  gets that expiry at creation (audit `user.expiry`); an admin can change or clear it per user.
- **Cap on users.** With `jllm.auth.oidc.max-users` > 0, a sign-in that would auto-provision a user above the cap is refused
  with `/?authError=user_limit` and the audit event `auth.provision.refused`; the cap counts every user of the instance
  (admins and break-glass accounts included) and does not stop existing users. Expired users free their place when the
  sweep removes them.

## Tool set of the `trial` role

Give the role an explicit list; a role only has the tools its `tools` patterns match, so leaving out `mcp__*` and
`billing__*`-style patterns means no MCP or REST source is reachable from it.

The full preset, with limits, is [below](#the-trial-role-preset).

Check the tool names in the role editor's tool list for your build: a name that does not exist matches nothing.

Web access, in the settings document (section `web`), which applies to `web_fetch` and `web_download` for everyone:

| Key | Value for the open test | Check |
|---|---|---|
| `web.blockLocalHost` | `true` (the default) | refuses loopback, link-local (incl. `169.254.169.254`), private, shared and reserved ranges, on the first URL and every redirect |
| `web.blockExtraAddresses` | your internal ranges and hosts: IP, CIDR, host or `*.suffix`, e.g. `["10.0.0.0/8", "*.corp.example.com"]` | a name that cannot be resolved is refused; addresses are pinned for the connection |
| `web.fetchMaxBytes` | default 5 MB; lower it | largest body `web_fetch` reads |

Also: every new host asks for approval (a `trial` user approves in the chat); https to http redirects are refused; the
guard covers only `web_fetch` and `web_download`, not MCP, REST sources or model calls, so put an egress filter in front
of the node ([Securing, web access](securing-and-enterprise-setup.md#web-access-settingsjson-section-web)).

- **No host work dirs.** `run_js` runs in the server's engine whatever the sandbox; files and `bash` exist only through
  the role's sandbox kind. Use `none`, or `docker-isolated` with `network: none`; never `shared-local` (it runs on the
  server). The web ignores MCP stdio servers; add none that reach internal systems.
- **Permissions:** add `permissions.deny` rules for anything that must never run, and visibility lists on every MCP and
  REST source that does exist.

## The `trial` role preset

A role to give strangers, with concrete limits for every [D3 key](role-limits.md#limits-per-user-rate-limits). The numbers
are a starting point for a small open test (a few hundred users, one node): tune them to your provider budget and
hardware. Create it with `POST /api/admin/roles` (administrator, the block below as the body; later changes `PUT /api/admin/roles/trial`) or
enter the same in the role editor; a value that does not validate is refused with 400.

```json
{
  "name": "trial",
  "tools": ["run_js", "web_search", "wikipedia_search", "web_fetch", "skill"],
  "approval": "ask",
  "toolPermissions": {"bash": "deny"},
  "sandbox": {"kind": "none"},
  "settings": {
    "limits": {
      "requestsPerMinute": 60,
      "runsPerHour": 20,
      "concurrentRuns": 1,
      "toolCallsPerDay": 300,
      "sandboxMinutesPerDay": 10,
      "uploadBytesPerDay": 10485760,
      "chats": 20
    },
    "allowed-modes": ["default", "plan"],
    "own-provider-keys": false,
    "cost-budget": {"limitUsd": 1.0, "period": "day", "action": "block"}
  }
}
```

| Key (D3) | Value | Meaning for one trial user |
|---|---|---|
| `requestsPerMinute` | 60 | API requests per minute (the UI polls, so do not go much lower) |
| `runsPerHour` | 20 | chat turns and flow runs started per hour |
| `concurrentRuns` | 1 | one run at a time |
| `toolCallsPerDay` | 300 | tool calls per day, all chats |
| `sandboxMinutesPerDay` | 10 | wall time of `bash` per day (only meaningful with a Docker sandbox; with `"kind": "none"` there is no `bash`) |
| `uploadBytesPerDay` | 10485760 | 10 MiB of uploads per day |
| `chats` | 20 | chats owned |

`cost-budget` is the per-user spend cap of the role ([Spend](../guides/litellm.md)): `block` stops runs of a user above
the daily $1.00 estimate; the budgets at LiteLLM (E21) are the hard cap, this one is the server-side estimate. Set the
`litellm` role setting (RPM/TPM, max budget) as well when the pilot uses LiteLLM. If you give the role a Docker sandbox
(`docker-isolated`, `network: none`), follow the [checklist](#sandbox-for-strangers-checklist) and keep `bash` allowed
only then.

**Warning when this is forgotten.** With `jllm.auth.oidc.auto-provision=true`, the default role (`jllm.auth.oidc.default-role`,
or the role mapping's default) must have limits. If every limit key of that role is 0 (or the entry is missing), the
server logs at startup, at WARN, `autoprovision-no-limits: Auto-provisioning is on and the default role '...' has no limits`,
and administrators see the same message as a red banner on the **Usage** tab and in `GET /api/admin/warnings`
(`[{"code": "autoprovision-no-limits", "message": "..."}]`, evaluated at each call, so saving limits on the role clears
it). It is a warning, not a refusal: the start is not blocked.

## Usage per user

*Administration, tab **Usage*** (`GET /api/admin/usage?period=day|week|month|total|2026-12`, CSV: `GET /api/admin/usage.csv`).
One row per user, highest estimated cost first:

| Column | Source | Scope |
|---|---|---|
| `estimatedCostUsd`, `unpricedTurns` | the spend ledger ([Spend](../guides/litellm.md)); the same data as the Spend tab | the period |
| `inputTokens`, `outputTokens`, `chats` | the counters of the chats the user owns now | all time; a deleted chat takes its tokens with it |
| `runs`, `toolCalls`, `requests`, `sandboxMinutes`, `uploadBytes` | the [rate limit](role-limits.md) counters, counted even for a role without limits | `jllm.cluster=redis`: every node, kept 30 days from a user's first count; `memory`: since this node started |
| `limitHits`, `limitHitsByKey`, `lastLimitHit` | every refusal by a role limit | as the counters above |
| `lastSeen` | last authenticated request | since this node started, on this node (also on a shared cluster) |

Admin only (403 otherwise). With `jllm.cluster=memory` a restart clears the counters and several nodes each report their
own; with `jllm.cluster=redis` they are shared in Redis (lost with a Redis restart). The cost and tokens come from the
shared stores. The CSV prefixes a text cell that starts with `=`, `+`, `-` or `@` with `'`
so a spreadsheet does not run it. The Usage tab also shows the [warnings](#the-trial-role-preset) and the demo content
button.

## Idle data retention and account expiry

Both off by default.

```properties
jllm.retention.idleChatDays=30        # delete a chat (with its workspace) not updated for 30 days; 0 = off
jllm.retention.idleWorkspaceDays=7    # empty the workspace of a chat not touched for 7 days, keep the chat; 0 = off
jllm.user-expiry-sweep-minutes=5      # the account expiry sweep (default 5)
```

- **Daily sweep**, first run 10 minutes after the start, then every 24 hours, on a daemon thread of the node; on a
  shared cluster one node sweeps per day (leader lease). A chat with a run in progress, on any node, is never touched.
- **Idle chat** (`idleChatDays`): last update of the chat older than the limit. The chat, its history, sub-agent runs,
  uploaded files and workspace go (`deleteWorkDir` then `deleteChat`, the same as the user's own delete). Audit
  `retention.chat.delete` (target: the chat id; detail: owner and idle since), actor `system`.
- **Idle workspace** (`idleWorkspaceDays`): the newest of the chat's last update and the newest file under the chat's work
  dir is older than the limit; the directory (files, `.jllm` history) is removed and the chat stays. Audit
  `retention.workspace.wipe`. Not applied when the sandbox uses a shared work dir (the command line project layout).
  Sandbox *containers* and their backups follow the sandbox `cleanup` policy, not this sweep.
- **Account expiry**: unchanged and complete. `UserExpirySweep` calls the admin delete, which runs the whole
  `UserLifecycle` (REVOKE, DATA, ACCOUNT phases: sessions, runs, chats, files, skills, plugin storage, tokens, sandbox on
  every host, spend, LiteLLM key, flow runs, rate-limit counters, legal acceptance, the user row) and audits `user.expire`
  and `user.expire.data`; the last admin is never removed and a failing step keeps the user for the next sweep.
  `jllm.auth.oidc.expires-after-days` sets the expiry of auto-provisioned users.
- Not removed by either: audit events (`jllm.audit.retentionDays` sweeps them) and backups.

## Legal pages

Opt-in; off by default. jllm ships **no legal text**. The files under [`docs/legal-templates`](../legal-templates/README.md)
are neutral placeholders marked as templates, to be written and reviewed by your legal advisers (that review is the
operator's, not something the software can do).

```properties
jllm.web.legal.enabled=true
jllm.web.legal.dir=legal             # folder with terms.md, acceptable-use.md, privacy.md, cookies.md (any subset, at least one)
jllm.web.legal.version=              # optional label; blank = the first 12 hex digits of the SHA-256 of the texts
jllm.web.abuseContact=abuse@example.com
```

- The pages are the markdown files (a small safe subset is rendered; raw HTML is not). They are read again when a file
  changes: no restart. The folder must hold at least one page or the start fails.
- `GET /api/legal` (public) returns the pages, `version`, `hash` and the abuse contact; the footer shows *Terms, privacy and
  cookies* and *Report abuse*.
- **Acceptance.** After sign-in the UI asks `GET /api/me/legal`. If `required`, a full-screen page shows the documents and
  an accept box; `POST /api/me/legal/accept {"hash": "..."}` records it. The audit event is **`legal.accept`**: actor and
  target the user, detail `version=<v> hash=<sha-256>`. The record (`{version, hash, at}` per user) is kept in the settings
  store, section `web.legalAcceptance`, and goes with the user on delete (step `legal-acceptance`).
- **A changed text asks everybody again.** Required means the accepted hash differs from the current one. Until accepted,
  the gate answers **403 `legal_acceptance_required`** to every API call of that user except `/api/me`, `/api/me/legal`,
  `/api/me/legal/accept`, `/api/logout` and `/api/auth/*` (enforced on the server, not only by the screen). A stale accept
  (the text changed while the page was open) is refused with 409.
- Multi-node: the acceptance sits in the shared settings store only with a SQL store; with files each node has its own.
- Open: the legal text itself, cookie consent decisions, and the review of the privacy statements against the deployment.

## Feedback

A thumb under each answer and a *Feedback* link in the footer (a general box). `POST /api/feedback`
`{"kind": "answer"|"general", "rating": "up"|"down", "comment", "chatId", "messageIndex"}`: an answer needs a rating and a
chat the user can see; a general entry needs a comment (at most 2000 characters); at most 500 entries per user (429).
Stored in the host's plugin storage (files or SQL, whichever the instance uses; plugin `jllm-feedback`, collection
`feedback`) with the user as owner, so it is part of the user's export and goes with a delete. Administrators:
*Administration, Feedback* tab, `GET /api/admin/feedback?kind=&limit=` (newest first, counts of up and down) and
`GET /api/admin/feedback.csv`. **No analytics**: nothing is collected except what the user sends.

## Demo content

Three global skills (`explain-simply`, `summarize-text`, `draft-email`), one global flow (`getting-started-summary`, one
model call that summarizes a text) and a getting-started chat. Install from *Administration, Usage*, **Install demo
content**, or `POST /api/admin/demo/install {"roles": ["trial"]}` (the roles the flow is shared with; empty = everybody),
or at startup with `jllm.demo.install=true` and `jllm.demo.roles=trial`. Nothing is overwritten: an existing skill or flow
of the same name is kept, so an edit stays. Audit `demo.install`. A user gets the chat with `POST /api/me/getting-started`
(a short exchange that explains the app, no model call, created once, titled *Getting started*); nothing creates it
automatically at the first sign-in.

## Sandbox for strangers: checklist

- [ ] Role `trial` sandbox kind `docker-isolated`, `network: none`, scope `chat` (not `user`: `user` shares a workspace
  across the user's chats), limits and `cleanup` set (`memory`, `cpus`, `pidsLimit`; `idleMinutes`, `action`,
  `maxWorkspaceBytes`, `maxImageBytes`) ([Sandboxes](../guides/sandbox.md#the-web-a-sandbox-per-role)).
- [ ] The image: digest-pinned, scanned, with `openssl` and the Python `ssl` module; only allowed images for the role.
- [ ] If the network is ever granted, or the role is `docker-open`: filter egress at the firewall or the Docker host (drop
  `169.254.169.254`, loopback, link-local, private ranges, the host's bridge addresses). jllm does not block it.
- [ ] Dedicated Docker hosts, cut from internal networks and the cloud metadata address, rootless, no other workloads:
  [Docker API credentials](docker-api-least-privilege.md) (E15).
- [ ] `sandbox.docker.runtime` set to an extra isolation runtime (`runsc` for gVisor, `kata`): the option passes
  `--runtime`; it is not tested here (open item H6.7). Optional `seccompProfile` and `apparmorProfile`
  (CI-tested manually, not on by default).
- [ ] Daemon access: TLS (`allowInsecure=false`), `bindAddress` private, `allowedClients` as CIDRs, firewall on the port.
- [ ] The web node holds no credentials for anything internal: no internal MCP tokens in the settings, no internal
  `env:` secrets, the model key is the only secret that matters, and it is spend-limited at the provider or LiteLLM.
- [ ] A user delete or expiry removes the containers, volumes and workspace snapshots on every allowlisted host
  ([Sandboxes, deleting a user](../guides/sandbox.md#deleting-a-user-userlifecycle)); a host that is down is skipped
  and named in the audit: repeat the delete.
- [ ] Alerts: [Alerting](alerting.md) (failed sandbox creation is the WARN log and the audit event `sandbox.create.failed`).

## Fast response tools

For an incident during the open test; all are admin only, audited, and need no restart. Administration, tab **Safety**.

| Tool | API | What it does |
|---|---|---|
| Runs kill switch (E21) | `GET\|PUT /api/admin/runs` `{"disabled": true, "message": "..."}` | While on, a non-administrator who starts a run gets **503** with `{"error": "Runs are disabled by the administrator: <message>. Your chats stay readable; try again later."}`. Covered start paths: a chat turn (`POST /api/chat/{id}/messages`), a steer that would start one, and every flow or task run (`POST /api/plugins/jllm-workflow-web/runs`, `.../tasks/{name}/run`, `.../runs/{id}/answer`, `.../runs/{id}/requests`, and the `/flow-start`, `/flow-resume`, `/flow-request` slash commands, which answer 503 too: the switch is published to the plugins as `RunStartGate`, and the flows engine asks it on each start, answer, request and walk). Slash commands that are not runs, reading chats and runs, and the UI keep working; `/api/health/ready` is **not** affected (unlike [maintenance mode](backup-and-restore.md), which refuses every non-admin request and makes readiness fail). Runs already walking are not cancelled; a flow run that waits for an answer cannot be resumed by a non-administrator while the switch is on; administrators are never refused. Persisted in the settings store (section `web.runsDisabled`, kept across restarts; not part of a backup); with `jllm.cluster=redis` every node follows at once (settings signal), else the other nodes of a shared SQL store pick it up every `jllm.maintenance.poll-seconds`. Audit `runs.disable` / `runs.enable`. The command line (`jllm-cli`) has no kill switch (single user). Sub-agents and tasks inside a run are part of that run |
| Disable a user (E27) | `POST /api/admin/users/{id}/disable` `{"reason": "..."}`, `POST .../enable` | One step: the user cannot sign in (password: 403, OIDC: `authError=disabled`), every live session of theirs stops counting (401), their runs are cancelled and killed, and their sandbox containers are stopped on every allowlisted Docker host. These are the `REVOKE`-phase steps of the user delete (`sessions`, `runs`, `sandbox-stop`), run through `UserLifecycle.revoke`; **no data is deleted**, workspaces, chats and backups stay, and `enable` lets the user in again (nothing restarts by itself). The answer lists each step (`steps`, `complete`); a failed step is reported and the call can be repeated. You cannot disable yourself. Persisted as the section `web.disabledUsers`; the flag goes away with the user (delete or expiry). Audit `user.disable`, `user.enable` |
| Active users (E27) | `GET /api/admin/active-users?limit=100` | Every user, busiest first: `runs` in flight, `lastSeen` (last authenticated request), `limitHits` (`total`, `last`, `byKey`: every refusal by a role limit), `spendDayUsd`, `spendMonthUsd` (estimate of the cost ledger), `disabled`. `lastSeen` is kept in memory by each node and restarts empty; `limitHits` too with `jllm.cluster=memory`, while `jllm.cluster=redis` shares it over the nodes |
| Report abuse link | `jllm.web.abuseContact` | An `https:`, `http:` or `mailto:` link, or an email address (turned into `mailto:`); anything else (for example `javascript:`) stops the start. Shown as *Report abuse* in the footer of every page, including the sign-in page, taken from the open `GET /api/auth/config` |

## Multi-node test

`test/stack/cluster_nodes.py` (TEST ONLY, standard-library Python) runs three `jllm-web` nodes as host processes of
the built jar, `node-a`, `node-b` and `node-c`, on the services of `test/compose/compose.cluster.yaml`: Redis,
PostgreSQL and MinIO on loopback ports, plus the Docker host of the script's docker CLI for the sandboxes. The nodes
reach PostgreSQL and MinIO through a TCP gate of the script, and `node-c` reaches Redis through a gate of its own: an
outage is a cut of the gate, so the services keep their data. The model is the offline `fake` provider, so it checks
the cluster, not a model.

```
py test/stack/cluster_nodes.py [--build] [--keep] [--quick] [--docker-host URL] [--report FILE]
```

Needs docker with compose, a JDK 21 (`JLLM_JAVA`, else `JAVA_HOME`, else `java`), the PostgreSQL driver
(`dist/template/fetch-sql-driver postgres`) and the packaged jar and starters (`--build` runs Maven). `DOCKER_HOST` is
dropped unless `--docker-host` is given: the local daemon. It checks, in order:

- the session of one node is valid on the other; a provider, the snapshot store (S3 on MinIO), a role and a user stored
  on one node are in force on the others; every node is ready (Redis, SQL, snapshot store);
- 3 failed sign-ins on one node lock the login on the other, and an unlock on either frees it;
- the runs kill switch set on one node refuses a run on the other at once;
- a run sent to one node is streamed to its end from the other;
- **kill mid-run**: a long run on `node-a`, `node-a` killed (no shutdown); its liveness lease expires, another node takes
  the run over (`run_failover` from `node-a`), a client that reconnects to `node-b` from its last event id catches up,
  and the stored chat ends with the answer; `node-a` restarts under the same id;
- **kill while holding a container**: `node-a` runs `bash` in the chat's container (step snapshot in MinIO, listed from
  `node-b`), is killed, and `node-b` reaches the same container with the file still there;
- Redis stopped: no node is ready; Redis back: all are;
- **PostgreSQL cut**: no node is ready; back: all are, a chat stored before is intact and a run in it finishes;
- **snapshot store cut**: no node is ready; a sandbox run still finishes (a failed step snapshot is a warning); back:
  all are ready and snapshots are stored again;
- **one node cut from Redis, alive, with a run in flight** (`node-c`): `node-c` is not ready, the others stay ready,
  another node takes the run over (`run_failover` from `node-c`) and finishes it; `node-c` is ready again once it
  reaches Redis, the stored chat ends with the answer (one of the two saves wins, the other run ends with an error),
  and `node-c` runs in that chat again. The tool effects of the
  stale run on `node-c` are not fenced (see [Deployment](deployment.md#state-and-scaling)); the fake model runs no tools
  here;
- **sweep leader change** (skipped with `--quick`, up to 3 minutes): the node that leads the user expiry sweep is killed
  and the leadership moves to another;
- the deleted test user leaves no container.

It prints `PASS`/`FAIL` per check and exits 1 on a failure, keeping the node logs. `--report FILE` writes the evidence
as JSON: commit (and whether the tree was dirty), jar name and SHA-256, Docker version, every check with its time, and
measured times (`failoverRunFinishedSeconds`, `postgresBackReadySeconds`, `partitionRunFinishedSeconds`). The workflow
`.github/workflows/cluster-drills.yml` runs it, with the [disaster recovery drill](disaster-recovery.md), on every
release tag and on demand, and keeps the reports as an artifact. Not covered: a load balancer in front (the script
addresses each node), Redis high availability (Sentinel or Cluster), load.

## Gaps

| Wanted | State |
|---|---|
| No-password mode (OIDC only) | mode `oidc` disables `/api/login` for everyone, admin included; an admin must be linked by a store edit or granted by role mapping (no admin API sets `externalId`) |
| Cap on total users (auto-provision refused above it) | `jllm.auth.oidc.max-users`; races between two simultaneous first sign-ins on different nodes can pass the cap by one (the count and the create are one step only inside a node) |
| Default expiry for auto-provisioned users | `jllm.auth.oidc.expires-after-days` |
| Scheduled wipe of idle chats and workspaces | `jllm.retention.idleChatDays`, `jllm.retention.idleWorkspaceDays` ([Idle data retention](#idle-data-retention-and-account-expiry)); containers and backups stay with the sandbox `cleanup` policy |
| Legal pages and acceptance | the mechanism exists ([Legal pages](#legal-pages)); the text does not, and is for legal advisers to write |
| Per-user usage view | [Usage per user](#usage-per-user); counters shared over the nodes with `jllm.cluster=redis`, else since the node started |
| GitHub as a sign-in | needs a broker; not tested |
| Gap list for alerts | see [Alerting](alerting.md) |
