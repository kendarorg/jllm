# Enterprise pilot and open test: what is missing

NO RETROCOMPATIBILITY

## Goal

List what stands between the current code and (A) an enterprise pilot, and (B) an open (public) test. Items already
tracked elsewhere keep their ID and are only referenced here.

- **Enterprise pilot**: one organization, 10-50 known users through its IdP (OIDC, or SAML via a broker), one web node,
  SQL store, Docker sandbox, real but limited-sensitivity data, a few weeks, a named admin on the customer side.
- **Open test**: a public instance, users not known in advance, untrusted input, our model keys and our Docker hosts,
  no sensitive data allowed.

## Status (2026-12-04)

Available in code: OIDC sign-in, IdP group to role mapping, roles with allow/ask/deny and approval, Docker sandbox (hardened
profile, remote hosts, TLS, leases, backups of idle containers), per-user provider credentials, LiteLLM per-user keys
and limits (smoke-tested against a real proxy with a fake upstream), SQL stores (SQLite, MySQL, PostgreSQL), health and
readiness endpoints (E2), audit store (file and SQL, hash chain, retention, admin query/export; E4), per-role rate limits
applied per user (E11) and an anonymous per-address limit, backup and restore with maintenance mode (E1), a `jllm-web`
container image and compose stack (E3), deleting a user deletes all their data plus a per-user export (E6), run kill switch
(`PUT /api/admin/runs`), disable/enable user, usage per user, feedback, demo content, legal pages mechanism, retention
sweeps, optional user expiry, OpenTelemetry/Micrometer plugins, security headers (CSP, Permissions-Policy, `no-store` on
`/api/**`), session cookie `Secure` behind a TLS proxy, CI with SBOM, Trivy, license report and OWASP scan, threat model
and acceptance criteria (`docs/enterprise/threat-model-and-acceptance.md`).

Still missing: CI green and branch protection on the tagged commit (owner), the pilot's real model and proxy,
authenticated ZAP scan and external pen test, PostgreSQL/MySQL restore and multi-node tests, real-IdP login check,
alerting gaps (per-status model error metric, metrics module in the web jar), legal text and review, operator work on the
Docker hosts.

**Decided**
- No invite codes, no waitlist, no captcha, in the pilot or the open test.
- Rate limits: default 0 (no limit) everywhere; set per role; every user of a role gets the role's limit as their own
  budget (counters per user, not shared by the role).
- Audit: one interface, a plain-file implementation and a SQL implementation.
- Backup/restore: full, per [backup-restore](backup-restore.md) plus workspaces (P5.2).
- Deleting a user deletes all their data.

## Designs

### D1. Health and readiness (E2)

- `HealthApi` in `web/jllm-web-commons`; no Spring Actuator dependency.
- `GET /api/health/live`: 200 `{"status":"up"}` while the process serves requests. Anonymous.
- `GET /api/health/ready`: 200 or 503 `{"status":"ready"|"not-ready"}`. Anonymous, no detail (no versions, hosts or
  errors). Checks, each with a short timeout (default 2 s, `jllm.health.timeout`):
  - store: SQL `SELECT 1` / file data dir writable;
  - model providers: `defaultProvider` configured and known (no network call to the provider);
  - Docker: main host reachable (`/_ping`) when at least one role uses a docker sandbox;
  - maintenance mode (from backup-restore): `ON` or `ENTERING` means not ready.
- `GET /api/admin/health`: same checks with per-check status, duration and error text. Admin only.
- `Gate` exempts both public paths from authentication, the default-password gate and the rate limiter.
- Results cached for 5 s so probes cannot load the store or the Docker host.
- Tests: each check up/down, 503 body carries no detail, anonymous access, admin detail.
- Docs: `deployment.md` (probe URLs for proxy, compose, Kubernetes), `securing-and-enterprise-setup.md` gaps table.

### D2. Audit store (E4)

Interface in `core/jllm-commons` (package `audit`), so the CLI and library can use it too:

```java
public interface AuditStore extends AutoCloseable {
    void append(AuditRecord r);                       // never throws to the caller: failures logged + counted
    List<AuditRecord> query(AuditQuery q);            // time range, actor, action prefix, target; paged, newest first
    int purgeBefore(Instant cutoff);                  // retention
}
public record AuditRecord(String id, Instant at, String actor, String action, String target,
                          String detail, String node, String chatId);
```

- Writer: a plugin `plugins/jllm-audit` (`AuditPlugin implements HarnessPlugin`). It takes an `AuditStore` and hooks
  `AUDIT`, `ROLE_CHANGED`, approvals (granted/denied), tool calls (`POST_TOOL`: tool name, outcome, no arguments or
  output by default; `jllm.audit.toolArgs=true` adds the arguments, truncated), runs (`PRE_AGENT`/`POST_AGENT`), sign-in
  and sign-out (raised as `AUDIT` by `AuthApi`/`OidcApi`, new). Writes go through a bounded queue and one writer
  thread; a full queue blocks rather than drops (configurable `drop` with a counter and WARN).
- Implementations:
  - `FileAuditStore` in the plugin: JSONL, one file per day (`audit-YYYY-MM-DD.jsonl`) under `jllm.audit.dir`,
    append-only, `fsync` per batch, each line carries the SHA-256 of the previous line (tamper evidence, verified by
    `query` and by an admin `verify` call). Retention deletes whole files.
  - `SqlAuditStore` in `web/jllm-sql`: table `audit_events` (new `Schema` step), insert-only from the application
    (no update path in code), index on `at`, `actor`, `action`. Retention deletes by `at`. Same hash chain column.
- Selection: `jllm.audit.store=none|file|sql` (default `file` when `jllm.store=file`, `sql` when `jllm.store=sql`).
  `AdminAudit` keeps logging to `jllm.audit`; the hook stays for custom sinks.
- Retention: `jllm.audit.retentionDays` (default 365, 0 = keep forever), swept daily.
- Admin UI/API: `GET /api/admin/audit` with filters, CSV/JSONL export; read-only.
- Audit records are not in the settings backup and are not deleted with a user (accountability); retention purges them.
- Tests: both stores against the same contract test (file in temp dir, SQL on SQLite; MySQL/PostgreSQL in the SQL IT
  suite), hash chain break detected, retention, queue full behaviour, no secrets in records.

### D3. Rate limits (E11)

- Stored in the role's `settings` map under key `limits` (no new column; `Role.settings` exists). All values default
  to 0 = no limit:

  | Key | Counts |
  |---|---|
  | `requestsPerMinute` | authenticated API requests of the user |
  | `runsPerHour` | chat turns and flow runs started |
  | `concurrentRuns` | runs in flight of the user |
  | `toolCallsPerDay` | tool calls (all chats) |
  | `sandboxMinutesPerDay` | wall time of sandbox commands |
  | `uploadBytesPerDay` | uploaded bytes |
  | `chats` | chats owned (total) |

- Every user of the role gets these limits for themselves (counters keyed by user id). A role change applies on the
  next request.
- Per address limit for anonymous endpoints (sign-in, OIDC callback, OAuth callback): global setting
  `jllm.web.rateLimit.anonymousPerMinute`, default 0; `LoginThrottle` stays as is.
- `RateLimiter` in `web/jllm-web-commons`: token bucket per user and key, in memory, per node (multi-node: each node
  counts its own; documented). Enforced in `Gate` (requests), chat/flow start (runs, concurrency), tool dispatch
  (tool calls, through a `PRE_TOOL` check that denies with a clear message to the model), sandbox executor (minutes),
  upload API (bytes), chat create (chats).
- Over the limit: HTTP 429, `Retry-After`, JSON body `{error:"rate_limited", limit:<key>, retryAfter:<s>}`; the chat
  UI shows it; an `AUDIT` event `limit.hit` (once per user/key/window, not per request).
- Admin UI: "Limits" section in the role editor; `GET /api/me/limits` shows the user their limits and current usage.
- Admins are subject to the admin role's limits (default 0).
- Replaces P5.4 and P5.7. Model token/spend limits stay in LiteLLM.
- Tests: each key at 0 (never limited), at N (N+1 refused), per-user isolation inside one role, role change, 429
  format, anonymous limit.

### D4. Backup and restore (E1)

- Settings, users, roles, skills, plugin storage, optional secrets and chats: [backup-restore](backup-restore.md)
  (P3.1) as designed, including maintenance mode.
- Workspaces and uploaded files (P5.2): new section `files/` in the same archive (opt-in `includeFiles`), streamed,
  size reported in the dry run; Docker sandbox workspaces through the existing tarball backup of `backup-remove`.
- Scheduled backups: `jllm.backup.schedule` (cron), `jllm.backup.keep` (count), into `jllm.backup.dir`.
- **Decided**: own module `web/jllm-web-backup` (details in [backup-restore](backup-restore.md)); only the
  maintenance state and its `Gate` check stay in `web/jllm-web-commons`.
- **Decided**: no porting between store kinds. An archive restores into the same store kind it was taken from (file
  to file, SQL to SQL); the manifest records the kind and a mismatch is refused in the dry run.
- Tested restore: an integration test per store kind that backs up a populated instance, restores into an empty one
  of the same kind and compares; a documented manual restore exercise for the pilot (criterion 11).

### D5. Deleting a user deletes all their data (E6)

- Add `UserLifecycle` steps so a user delete (and the expiry sweep) removes: chats and their history, uploaded
  files and chat workspaces, per-user skills, plugin storage of the user, tokens in `TokenStore` (OAuth, per-user
  provider keys), login sessions (the pending session-revoke step), per-user settings (`users.settings`), flow runs
  (exists), sandbox containers, volumes, tarballs and backup records on every allowlisted host (today main host only),
  LiteLLM key (exists), spend (exists), rate-limit counters.
- Order: revoke sessions and cancel runs first, then data, then the user row last; each step idempotent so a failed
  delete can be repeated; the result lists each step ok/failed and is raised as `AUDIT`.
- Not deleted: audit records (D2) and settings backups already taken (they age out with `jllm.backup.keep`); both
  stated in the privacy notice.
- Admin export of one user's data (zip of the same sections) before delete, for data-subject requests.
- Tests: a user with data in every store is deleted and nothing with their id remains (file and SQL stores).

## A. Enterprise pilot

### A1. Blockers (must be done before the pilot starts)

- [x] E1 Backup and tested restore (D4; P3.1, P5.2, H6.13). Closes acceptance criterion 11 once the manual exercise is done.
  Done 2026-12-03: module `web/jllm-web-backup`, `MaintenanceState` + `Gate`, UI tab, [docs](../docs/enterprise/backup-and-restore.md)
  with the manual restore exercise and the pre-upgrade backup step (deployment.md, Upgrades). Verified: `BackupRestoreTest`
  (file and SQLite round trip into an empty instance, compared item by item and by a second dry run; refusals; rollback after a
  mid-restore failure), `MaintenanceWebTest`, `ArchiveTest`, `MaintenanceStateTest`, plugin-storage listing on file and SQLite,
  plus the unchanged suites of web-commons, spring-starter, sql and jllm-web. Not verified: PostgreSQL/MySQL restore, a real
  Docker daemon (sandbox tarballs via a stand-in), several nodes, restore under load, web jar subcommands (not built), the
  manual exercise itself (criterion 11 stays open until the pilot records it). See [backup-restore](backup-restore.md) for deviations.
- [x] E2 Health and readiness endpoints (D1).
- [x] E3 Shippable `jllm-web`: container image (non-root, read-only root fs, pinned base, scanned in `supply-chain`),
  and a compose example: web + PostgreSQL + TLS proxy (+ optional LiteLLM, Keycloak as broker); health probes from E2.
  Includes P5.5 (TLS recipe).
  Done 2026-12-03: `docker/web/Dockerfile`, `scripts/tools/build-web-image.sh`, `deploy/compose/`, `deployment.md` (image, compose,
  TLS). Verified locally: image build, stack up behind Caddy, `/api/health/live` and `/ready` 200 over TLS, uid 10001, read-only root,
  both optional profiles start. Not verified: the Trivy job (CI only), ACME certificates, a real OIDC login through Keycloak,
  LiteLLM key provisioning (E10), the Docker sandbox in the image (not supported: no Docker CLI).
- [x] E4 Audit store (D2). Durable store part of H6.10; SIEM export stays open.
- [x] E5 Upgrade procedure: schema migration between releases (`Schema` steps), back up before (E1), rollback,
  release notes listing breaking changes (no compat shims, so every breaking change must be written down).
  Done 2026-12-03 (docs): deployment.md (Upgrades: schema migration, release notes, rollback checklist) and
  `RELEASE-NOTES.md` (template, breaking changes after `v2.2.0-jllm` found by comparing the tag with the working tree).
  Not verified: a migration between two real released artifacts (the tests set a database back to versions 6, 7, 9 on
  SQLite; the MySQL and PostgreSQL container tests need Docker); the notes are not a full line by line diff review, redo
  them on the tagged pilot commit.
- [x] E6 Deleting a user deletes all their data, plus per-user export (D5).
  Done 2026-12-03: phased `UserLifecycle` steps, `GET /api/admin/users/{id}/export`, `UserDeleteAllDataTest` (file and SQLite).
- [x] E7 Settings follow-ups that hit an admin in the first days: F1, F2, F4 (phase 5c). F3 only if two nodes.
  Done 2026-12-03: F1, F2, F4. F3 only if the pilot runs two nodes.
- [~] E8 Release evidence: H6.1 (full `mvn test`, coverage, CI green, branch protection) on the tagged pilot commit;
  OWASP scan with no CVSS >= 7 (criteria 1 and 2).
  Run here 2026-12-04 on a rsync copy of the working tree (uncommitted, branch `15-litellm-integration`): full reactor
  `mvn test`, 57 modules, BUILD SUCCESS, 3118 tests, 0 failures, 0 errors, 21 skipped (existing assumptions; the
  container-based PostgreSQL/MySQL ITs are not in `mvn test`, so they were not run). Two stale test stubs
  (`AuditPluginTest`, `JllmMicrometerAutoConfigurationTest`: no `services()`) failed on the first run and were fixed.
  OWASP dependency-check (`mvn -Powasp verify`, plugin 13.0.0, the local NVD data copied from the Windows `.m2`,
  `autoUpdate=false`, so the data is as of the last download, 2026-12-03): 225 dependencies, 0 vulnerabilities, none with
  CVSS >= 7; the .NET assembly analyzer was not run (no `dotnet`). Coverage (`-Pcoverage`): lines 88.2%, branches 75.9%
  (`docs/coverage/README.md`). Open, owner task: CI green on the tagged commit and branch protection (not checkable
  here); rerun all of the above on the tagged commit.
- [x] E9 Docs match the code: the `Known gaps` table in `securing-and-enterprise-setup.md` is stale (per-user model
  credentials, dependency scanning, metrics module exist); [secdoc](secdoc.md) tasks 0-2; [saml](saml.md) doc fixes.
  Done 2026-12-03: gaps table re-checked against the code (health, audit, rate limits, user delete, backup, image,
  per-user credentials, scanning); `docs/enterprise/authn-and-authz.md` (sections 1-5, 10, SAML through a Keycloak broker);
  the sign-in lockout numbers were wrong in two pages (3 failures lock a login 30 min, 100 attempts lock an address 10 min)
  and are fixed. secdoc task 0 (precedence tests) and the executable scenarios, key-scan test and review are not done: the
  page says so under Known gaps.
- [x] E10 LiteLLM real-proxy smoke test ([litellm](litellm.md)) if the pilot uses LiteLLM for spend limits.
  Done 2026-12-04 against a real LiteLLM proxy (`main-v1.80.0-stable`) with a **fake upstream model** (deterministic,
  `samples/fakeLlm-openai`): verifies the integration, not a real provider ([docs](../docs/enterprise/litellm-smoke.md),
  `scripts/test/litellm_smoke.py`, 21 checks). Still owner tasks on the pilot's proxy: a real model, streaming usage from the
  vendor, tool calls through the proxy.

### A2. Should (pilot can start, done during it)

- [x] E11 Rate limits per role, applied per user (D3); replaces P5.4 and P5.7.
- [x] E12 Restrict the shared OAuth login to chosen users or roles (open item of provider auth).
  Done 2026-12-03: `oauth.sharedAllow` (user ids and `role:<name>`), checked at each use, clear error; [docs](../docs/guides/provider-auth.md). Test: `SharedProviderCredentialTest`.
- [x] E13 Admin view of usage per user: runs, tokens, estimated cost, sandbox time, limit hits (metrics + D3 counters).
  Done 2026-12-03: `UsageApi`, `GET /api/admin/usage(.csv)`, Usage tab ([docs](../docs/enterprise/open-test-recipes.md#usage-per-user)).
  Tests: `OpenTestFeaturesWebTest`, `UsageCellTest`. Runs, tool calls, sandbox time and limit hits are per node and in memory
  (reset at restart); tokens are those of the chats the user still owns; cost is the spend ledger.
- [ ] E14 H6.2 TLS tests against a real remote Docker host, only if the pilot uses remote hosts.
- [~] E15 H6.6 least privilege for the Docker API credentials (dedicated host for sandboxes, no other workloads).
  Recipe done: [docs](../docs/enterprise/docker-api-least-privilege.md). Operator work on the pilot's hosts and H6.6 stay open.
- [~] E16 Alerting recipe: tool-argument validator failures, sandbox create errors, provider 429/5xx, budget hits,
  limit hits, audit write failures, readiness down.
  Recipe done: [docs](../docs/enterprise/alerting.md), each signal mapped to its metric, log line or audit event. Gaps
  (no signal in code): failed sandbox creation, `cost-budget` blocks, per-status model errors, metric for limit hits and
  for audit failures; the `jllm-web` jar has no metrics module (add `jllm-micrometer`).
  Update 2026-12-03: gaps closed except per-status model error metrics: WARN log and audit `sandbox.create.failed`, WARN log and audit
  `budget.blocked`, Micrometer `jllm.limit.hits`, `jllm.audit.events`, `jllm.audit.failures` (alerting.md updated). The web jar still has no metrics module.

### A3. Accepted in writing for the pilot (not done)

Single node (no multi-instance failure test), no external pen test (an internal review plus the threat model instead),
no DR exercise beyond E1, no SCIM, role evaluated at sign-in only, prompt injection not solved, text-only model input, LiteLLM integration
verified only against a fake upstream (E10), not a real provider.
These go in the pilot agreement, with the acceptance criteria table of `threat-model-and-acceptance.md` filled.

### A4. Non-code

**Decided:** the pilot is run from `docs/enterprise/pilot_template.md` (one copy per pilot, with its checklists);
E17-E19 fill it, A3 is its section 6.

- [ ] E17 Pilot agreement: scope, allowed data classes, model provider and its data terms (DPA, region, retention),
  success criteria, duration, exit (data returned through D5 export and deleted, evidence from the audit store).
- [ ] E18 Support: contact, response times during the pilot, how bugs are reported, incident owners (section 4 of the
  threat model with names).
- [x] E19 Pilot admin guide: one page from install to first user (IdP setup, roles, limits, sandbox, model keys,
  backup, audit), linking the existing pages; a feedback form or issue template for pilot users.
  Done 2026-12-03: `docs/enterprise/pilot-admin-guide.md`, `.github/ISSUE_TEMPLATE/pilot-feedback.yml`.

## B. Open test (in addition to A1)

### B1. Blockers

- [~] E20 Entry: OIDC only (no password mode), public IdP (GitHub, Google) or a broker, `auto-provision` into a
  `trial` role; only verified emails may link to an account (unverified-email linking risk); optional cap on total
  users (auto-provision refused above it). No invite codes, no captcha.
  Recipe done: [docs](../docs/enterprise/open-test-recipes.md). Verified in code: OIDC only mode, auto-provision into a
  role, unverified email refused (`email_not_verified`). Done 2026-12-03: `jllm.auth.oidc.max-users` and `expires-after-days`
  (`OidcTest`). Still open: no admin API to set `externalId` (an admin in `oidc` mode needs a store edit or role mapping).
- [x] E21 Spend control: LiteLLM mandatory, per-user daily budget and RPM/TPM on the `trial` role, a global budget with
  a kill switch that stops all runs (maintenance mode from E1, or a lighter `runs disabled` flag).
  Kill switch done 2026-12-03: `PUT /api/admin/runs`, Safety tab, audit, 503 for non-admin run starts (`SafetyWebTest`); the LiteLLM
  budgets and `trial` limits are configuration, not verified here.
  Update 2026-12-03: gap closed, the switch also stops flow and task runs (start, answer, request, proceed, the `/flow-*`
  slash commands): `RunStartGate` service published by the web host, asked by `WorkflowApiImpl` (`RunStartGateTest`,
  `RunsSwitchTest`). Update 2026-12-04: budget and RPM enforcement and the kill switch verified on the real-proxy smoke (fake upstream, E10).
- [x] E22 Limits on the `trial` role (D3, E11 mandatory here): requests, runs, concurrency, tool calls, sandbox
  minutes, upload bytes, chats; anonymous per-address limit set.
  Done 2026-12-03: documented preset with a value for every D3 key ([docs](../docs/enterprise/open-test-recipes.md#the-trial-role-preset)),
  saved through the role API by a test that reads the doc block (`OpenTestFeaturesWebTest`); WARN log `autoprovision-no-limits`
  at startup and `GET /api/admin/warnings` (Usage tab banner) when auto-provision is on and the default role has no limits
  (`AdminWarnings`). No `trial` role is created by a shipped default; the numbers are a starting point.
- [~] E23 Sandbox for strangers: hardened profile, `none` network (or egress through an allowlisting proxy), dedicated
  Docker hosts cut from internal networks and the cloud metadata address, rootless, gVisor through
  `sandbox.docker.runtime` tested (H6.7), H6.6 done. The web node holds no credentials for anything internal.
  Checklist written ([docs](../docs/enterprise/open-test-recipes.md#sandbox-for-strangers-checklist)); gVisor testing and
  the operator work are open.
- [~] E24 Tool set of the `trial` role: no MCP/REST sources that reach internal systems, `web_fetch` with
  `blockLocalHost` and extra blocked ranges, no host work dirs.
  Recipe done ([docs](../docs/enterprise/open-test-recipes.md#tool-set-of-the-trial-role)); the role itself is not created
  by any shipped default.
- [x] E25 Account expiry on (`UserLifecycle` sweep) after N days, deleting all data (D5); scheduled wipe of idle
  workspaces and chats.
  Done 2026-12-03: `RetentionSweep` (`jllm.retention.idleChatDays`, `jllm.retention.idleWorkspaceDays`, 0 = off, daily,
  audit `retention.chat.delete` / `retention.workspace.wipe`; `RetentionSweepTest`). The account expiry sweep already called the
  full `UserLifecycle` delete (`UserExpirySweep` -> `AdminApi.expireUsers`); documented. Not verified: a real multi-day run,
  Docker containers (the sandbox `cleanup` policy keeps those).
- [~] E26 Legal pages in the UI: terms of use, acceptable use, privacy notice (data sent to the model provider,
  retention, what deletion keeps: audit, backups), cookies, abuse contact; acceptance recorded at first sign-in (audit).
  Mechanism done 2026-12-03, `[~]` because the legal text is for humans: `jllm.web.legal.*`, pages from markdown files, footer
  links, blocking accept screen enforced by the gate (403 `legal_acceptance_required`), audit `legal.accept` with version and hash,
  asked again when the text changes (`LegalApiTest`, `OpenTestFeaturesWebTest`); neutral placeholder templates under
  [docs/legal-templates](../docs/legal-templates/README.md), marked as templates to be reviewed by legal. Open: the actual
  text, its legal review, cookie consent decision, checking the privacy statements against the deployment.
- [x] E27 Fast response tools for an admin: disable a user and kill their runs and containers at once; list of the
  most active users, spend and limit hits; a public `report abuse` link.
  Done 2026-12-03: `POST /api/admin/users/{id}/disable|enable` (`UserLifecycle.revoke`), `GET /api/admin/active-users`,
  `jllm.web.abuseContact` footer; [docs](../docs/enterprise/open-test-recipes.md#fast-response-tools). Tests: `SafetyWebTest`,
  `UserLifecycleTest`, `OrphanSweepHostsTest`.
- [ ] E28 External test before opening: at least an automated scan (OWASP ZAP) of the web app and an external pen
  test of auth, chat API, uploads and the sandbox (H6.14); findings fixed or accepted.
  Automated half done 2026-12-04 (kept `[ ]`: the external pen test is open): ZAP baseline, 0 FAIL, 6 WARN, `Permissions-Policy`
  added ([docs](../docs/enterprise/litellm-smoke.md), `scripts/test/zap_baseline.py`). Authenticated scan not done.

### B2. Should

- [ ] E29 Monitoring dashboard and alerts (E16) with spend and abuse signals; status page fed by E2.
- [x] E30 In-app feedback (per answer and general) stored for analysis; opt-in usage analytics only.
  Done 2026-12-03: `FeedbackApi` (plugin storage, so file or SQL; owner = user, so export and delete cover it), thumbs under
  answers, footer box, admin Feedback tab, list and CSV ([docs](../docs/enterprise/open-test-recipes.md#feedback)). No analytics
  (none collected). Test: `OpenTestFeaturesWebTest`. Not tested against SQL storage.
- [x] E31 Demo content: sample skills, flows and a getting-started chat for the `trial` role.
  Done 2026-12-03: `DemoContent` (3 skills, flow `getting-started-summary`, getting-started chat), admin action and
  `jllm.demo.install` ([docs](../docs/enterprise/open-test-recipes.md#demo-content)). Tests: `OpenTestFeaturesWebTest`,
  `DemoFlowTest` (the flow validates and runs with a fake model). The chat is created on request, not automatically.
- [ ] E32 Load test: concurrent users per node, sandbox creation rate, SSE connections behind the proxy.
  Minimal script done 2026-12-04 (`scripts/test/load_test.py`, fake upstream, no sandbox): 8 users x 2 runs and 30 SSE
  connections through Caddy, no errors. Kept `[ ]`: no per-node capacity figure, no sandbox creation rate, one run at a time by default.

## Order

1. E9, E7 done; E8 partly (evidence run here 2026-12-04, CI and branch protection are the owner's).
2. E2, E4, E11 done (D1-D3); E3 done.
3. E6 (D5) and E1 (D4) done.
4. E5, E10 done; A4: E19 done, E17-E18 are non-code owner tasks. Pilot can start once E8 is finished on the tagged commit.
5. Rest of A2 during the pilot: E12, E13 done; E14 open; E15, E16 recipes done.
6. Open test: E20-E27 done or recipe-only (`[~]` items above), E28 automated half done (external pen test and authenticated scan open, to run last on the final build); E29, E32 open.
