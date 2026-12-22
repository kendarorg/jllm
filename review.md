# Enterprise-worthiness review

Date: 2026-12-18. Branch `reorganize261210`, commit `9385155f`.
Status updated: 2026-12-19, commit `a1688687` (five commits, 138 files since the review).
PoC analysis added: 2026-12-20, commit `0f2e653f` (section 11).

## Scope and method

- Read-only inspection of sources, build files, workflows and docs. Nothing was built, run or tested.
- Excluded on request, not scored: single committer, no third-party review, large commits, coverage level.
- Sections 3 and 4 come from two code audits; the High findings and the items marked (checked) were re-read.
- Status update: every finding was read again against the code, workflows and docs at `a1688687`; nothing was built,
  run or tested. Each finding carries a status: **Fixed**, **Partly fixed** or **Open**. Measured counts (section 2,
  test counts, section 9) are those of `9385155f` and were not measured again.

## 1. Verdict

Fit for a controlled pilot inside one organization, on Linux, behind the compose stack, with flows limited to trusted
authors. Not yet fit for unattended enterprise production.

The architecture and the security core hold up under reading: one tool gate that fails closed, a framework-free core
with enforced layering, versioned SQL migrations, a deliberate cluster design, and a hardened deployment. The agent
runtime and the web platform are the strong part. The default settings, `webSafe` and `cliSafe` are for testing; a real setup is built with the setup wizard, which
covers store, sign-in, roles, sandbox kind per role and users with a review of every weakened setting (section 4a).

The security position is the product of several recorded hardening passes (section 3), and no High security finding
remains after reading the reported ones against the documented decisions.

What blocks production:

- ~~Flow engine correctness: cancel does not stop a run, waiting deadlines are never enforced, runs are not recovered
  at start (4.1, 4.2, 4.3).~~ **Fixed.**
- ~~A long-lived server leaks per-chat state and has no idle timeout on model streams (4.6, 4.7).~~ **Fixed.**
- CI gates nothing: `main` is unprotected and the sandbox isolation tests are manual (5.1, 5.2, 5.9). **Open**; the
  setup step no longer fails on throttling (5.10, fixed).
- There is no release or compatibility contract for the artifacts on Maven Central (section 7). **Open.**
- Multi-node is exercised by hand, at small scale (6.1). **Open.** Database restore is now automated on PostgreSQL
  and MySQL (6.2, fixed).

## 1a. Scores by part

Out of 10, for enterprise use of a real setup (wizard, SQL store). 10 means nothing to ask for; 5 means it works
but has open defects that matter in production. A score marked * rests on documentation or an audit report, not on
code read for this review. The scores are a reading of the findings of each section, not a measurement: a difference
of one point is noise. "Was" is the score of 2026-12-18 where it changed.

| Part | Score | Was | Why | Section |
|---|---:|---:|---|---|
| Architecture and module structure | 9 | | framework-free core, layering enforced by a test, ports with two implementations each | 2, 4 |
| Agent runtime and tool gate | 9 | | one choke point that fails closed; sub-agents, scripts and flow tasks re-enter it | 3 |
| Security enforcement | 8 | | several recorded hardening passes; two Medium points open (taint under `ALLOW`, read deny rules) | 3 |
| Sandboxing | 8 | | hardened Docker kinds per role, path jail, seccomp and AppArmor profiles; confinement off Linux needs Docker | 3 |
| Identity and sign-in | 7 | | careful OIDC and session code; one provider, no SAML, no SCIM, role mapping at sign-in only | 3, 6 |
| SQL persistence | 8 | | prepared statements, versioned migrations under a lock, versioned chat save; whole-log chat save, unbounded listing | 4 |
| Multi-node | 7 | 6 | deliberate lease design with node-death takeover; split-run window documented and no longer overwrites history; tested on two nodes only | 4, 6 |
| Long-running server behaviour | 8 | 6 | bounded queues, retries and timeouts; idle chats evicted, stream idle timeout, runs stopped at close | 4 |
| Flow engine | 7 | 5 | durable journal and step model; lock per run, cancel honoured, deadlines swept, recovery at start | 4 |
| Setup wizard * | 8 | 7 | covers the whole first setup with a review and a safe apply; audited, findings fixed; one instance only | 4a |
| Deployment artefacts | 8 | | non-root read-only image, hardened compose stack, health probes | 6 |
| Supply chain | 8 | | dependency and image scans that fail the build, SBOM with attestation, CodeQL, secret scanning; actions by tag, Dependabot off | 5 |
| CI | 7 | 6 | broad workflows, OS matrix, cached and retried setup; `main` unprotected, isolation tests manual | 5 |
| Tests | 8 | | 3,644 tests, real databases and Redis, adversarial cases; 54 files sleep | 4, 5, 9 |
| Audit and observability * | 7 | | hash-chained audit, OpenTelemetry, Micrometer, alerting guide; no correlation context in logs | 4 |
| Backup and restore * | 8 | 6 | checksums, dry run, rollback point; automated restore tests on file, SQLite, PostgreSQL and MySQL | 6 |
| Documentation | 8 | | complete enterprise set with candid limits; a few stale statements | 8 |
| Release and compatibility | 3 | | no release notes, no compatibility rule, fixes on the latest release only | 7 |
| **Overall** | **7** | | strong engineering and security core; CI gating and the release contract hold it back | 1 |

## 2. Size and structure (measured at `9385155f`)

| Area | Main lines | Test lines |
|---|---:|---:|
| `core` (37 modules) | 61,176 | 44,831 |
| `wizards` | 19,820 | 6,749 |
| `web` | 16,965 | 4,379 |
| `plugins` (12 modules) | 12,632 | 10,915 |
| `jllm-cli` | 3,228 | 2,885 |
| `frameworks` (6 starters) | 3,215 | 2,643 |
| `jllm-web` | 2,139 | 9,124 |
| Total (with `samples`) | 119,421 | 81,625 |

- Test code is 68% of main code by lines.
- Two main classes exceed 1,000 lines (`ContainerRegistry` 1,480, `RemoteExecSandboxExecutor` 1,210); the next is
  `AgentService` at 975 (larger since the fixes of 4.7 and 4.8).
- 5 `TODO`/`FIXME`/`XXX`/`HACK` lines in main sources; 670 test files, none `@Disabled`.
- Provider, sandbox, MCP, context and store code are separate modules with `-test` support modules
  (`jllm-harness-llm-test`, `jllm-harness-sandbox-test`, `jllm-mcp-test`); Spring is confined to `libs/frameworks/` starters.

## 3. Security enforcement in code

Source: a read-only code audit. Items marked (checked) were re-read for this review; the rest are as reported by the
audit and carry its file references. Paths are shortened to the class name.

Strengths:

- One choke point for tool calls: `ToolExecutor` runs schema check, pre-hook, role policy, deny rules and approval in
  that order; a hook or permission exception becomes an error result, and an unattended "ask" becomes a deny.
- `run_js` inner calls and workflow model steps re-enter the same authorization (`LoopRunScope`, `SubAgentRunner`).
- Web access: chat ownership is checked on the matched handler pattern and on any `chatId` parameter, a foreign chat
  answers 404 (`ApiInterceptor`); the admin check is a separate interceptor; flow runs are checked per owner.
- Sessions: 32-byte random tokens, HttpOnly, SameSite=Strict, stored hashed in SQL, plus an Origin / Sec-Fetch-Site
  check.
- Sign-in: constant-time compare, equal cost for unknown users (checked, `PasswordHasher.verify`), lockout per login
  and address; `X-Forwarded-For` is ignored unless a trusted proxy is set.
- OIDC: single-use state bound to a cookie, nonce, PKCE S256; RS256/ES256 only; issuer, audience, expiry and nonce
  checked; admin accounts are never linked by e-mail.
- Token store: AES-256-GCM with a random nonce, associated data bound to user and source, key rotation; startup
  refuses clear-text tokens on an exposed server (`TokenCipher`, `TokenKeyGuard`).
- Path jail: per-component `openat` / `O_NOFOLLOW` walk, re-judging of link hops, refusal to write through a foreign
  hard link (`PathJail`).
- Docker sandbox: read-only root, all capabilities dropped, `no-new-privileges`, memory, CPU and pid limits, non-root
  user, network `none` or a per-container network (`ContainerRegistry`).
- SSRF guard on `web_fetch`: every redirect hop checked, the resolved address pinned, on by default.
- Adversarial test classes exist by name for each of these (`PathJailRaceTest`, `SymlinkCasesTest`, `SsrfCasesTest`,
  `CsrfBackstopTest`, `ToolExecutorAuthorizeTest`, `FilesControllerJailTest`, `OidcTest`); their assertions were not read.

Hardening history (`docs/reference/history.md`). The state above is the result of repeated, recorded hardening
passes, not of a first design:

- Section 9: a full code review with about 70 findings, each decided (fix, design choice or accepted): path jail on
  real paths, checkpoint and backup unpacking, REST path resolution before allow and deny, project settings limited to
  adding deny rules, taint that lasts while the content is in context.
- Section 22, shared deployments: address guard on every redirect hop, fail-closed gate, token key guard, default
  password gate, security headers, `ToolExecutor.decide` as a pure function checked over the whole input space.
- Section 26, remote Docker: plain `tcp://` refused, pinned certificates with rotation, daemon limits, shared leases.
- Section 27: spend budgets, per-role limits, hash-chained audit log, backup and restore.
- Sections 33 and 34: node id safety, and failure paths made to fail closed (validator errors, unreadable protected
  paths, corrupt backup records, staged archive restore).

The rows below are therefore read against the documented decisions: a capability that is off by default, granted by
an administrator and documented as unconfined is a design choice, not a defect.

Reviewed and not counted as findings:

- Test defaults (seeded `admin`, `poweru`, `guest` with the password equal to the id; the demo users of the wizard's
  ready-made setups): they exist so the product can be tried without building a server. A real setup is built with
  the wizard.
- `run-command` in flows: a host shell by design, off by default, administrators only, refused at save for a user
  without the right, documented as unconfined. Confined shell work goes in a task step, in the sandbox of the role.
- The administrator password logged once with `use-real-password`: documented, and it concerns the test
  configurations.
- Egress of a sandbox with network: the default kind has no network; `docker-open` is an administrator's choice, and
  the limits doc tells to firewall that network.
- `shared-local` without confinement on Windows and macOS, and the junction race of the Windows path jail: limits of
  the operating system, documented; the Docker kinds are the confined choice there.
- Administrators can read every chat: the usual position of a team or enterprise product, where the organization
  owns the conversations.

Remaining points:

| # | Severity | Status | Finding | Evidence | Scenario |
|---|---|---|---|---|---|
| 3.5 | Medium, to decide | Open | An administrator `ALLOW` on a tool skips taint gating | `ToolExecutor.java:352-354, 370`; no statement found in the docs | injected web content triggers an allow-listed tool with side effects, without a prompt. Either intended (then state it in the security model) or to change |
| 3.6 | Medium, to verify | Open | A `read_file(...)` deny rule does not cover `ls`, `glob`, `grep` or `bash` | `PermissionRules.java:169-174` | a file denied for reading is read through `grep` (not traced end to end) |
| 3.8 | Low | Open | PBKDF2-SHA256 at 210,000 iterations | `PasswordHasher.java:32` | below current OWASP guidance |
| 3.9 | Low | Open | The CSP allows `'unsafe-eval'`; `server.error.include-message=always` | `SecurityHeadersFilter.java:21`, `application.properties:26` | weaker XSS containment; internal messages reach clients |
| 3.10 | Low | Open | Input changed by a pre-hook is not validated again against the schema | `ToolExecutor.java:214` | a faulty hook passes malformed input to a tool |

Not verified: REST tool base-URL authority (no address policy in `RestApiToolProvider`), `FilesApi` and `OAuthApi`
internals, audit tamper evidence, the log redaction pattern set, the backup module.

## 4. Architecture, persistence, cluster, resilience

Source: a read-only code audit. Items marked (checked) were re-read for this review; the rest are as reported by the
audit and carry its file references.

Strengths:

- The core has no application framework: no Spring import in `libs/core/*/src/main`; core dependencies are Jackson, SLF4J,
  HikariCP, jsoup, swagger-parser and a JSON schema validator. Layering is enforced by an ArchUnit test
  (`ModuleLayeringTest`).
- Ports and implementations are separate: five cluster ports with memory and Redis implementations, stores with file
  and SQL implementations, one `StreamingCall` under the model clients.
- SQL: every statement is a `PreparedStatement` with bound arguments through `Tx`; HikariCP pool; SQLite in WAL mode
  with a busy timeout and IMMEDIATE transactions.
- Schema: 17 versioned, idempotent migration steps under a database lock; a schema newer than the code is refused;
  leases use the database clock.
- Budget admission is one conditional `UPDATE` per turn (`SqlSpendingManager`).
- Cluster: lease changes are owner-checked in Lua, duplicate node ids are detected, commands are rejected and not
  queued when Redis is down, a run that learns it lost its lease is fenced.
- Model calls: connect and request timeouts, retry on 429 and 5xx with `retry-after` and a capped wait budget, one
  credential refresh on 401, cancellation that aborts the HTTP call.
- Back-pressure: bounded subscriber queues with drop and replay; the cluster append queue is capped.
- Storage: the SQL store (SQLite, MySQL, PostgreSQL) is the one for a real setup; the file store is there to ease
  testing, and is judged as such. Even so it writes a temporary file and moves it atomically, with fsync for chats.
- Error handling: no empty catch-all block; 293 catches carry a `// boundary:` reason; the audit log is hash-chained
  with a fail-closed option.
- Tests: 3,644 `@Test` methods; 18 files use mocks; eight Testcontainers classes run real MySQL, PostgreSQL and Redis.
- The largest classes (`ContainerRegistry`, `RunCluster`) each do one job.

Defects and risks:

| # | Severity | Status | Finding | Evidence | Scenario |
|---|---|---|---|---|---|
| 4.1 | High | Fixed | A cancelled flow run is not stopped: `cancel` saves `CANCELLED`, the walking thread never checks it and saves its own record; there is no lock per run (cancel path checked) | `FlowEngine.java:183-190, 209, 239` | a cancelled run goes on and ends "completed"; two answers at the same time walk one run twice. Now: a lock per run id (`FlowEngine.locked`), a check between steps (`checkOpen`), and a save that stops when the run ended in the store |
| 4.2 | High | Fixed | Flow waiting deadlines are never enforced: `FlowEngine.expire` has no caller in main sources (checked) | `FlowEngine.java:167` | a question with a waiting time waits for ever. Now: the sweep of `WorkflowWebPlugin` calls `expireWaiting` every `sweepSeconds` (default 30), as leader on several nodes |
| 4.3 | High | Fixed | Flow runs in progress at a crash are not recovered at start; a step interrupted mid-way runs again on the next `proceed` | `FlowEngine.java:137-144`, `WorkflowWebPlugin.java:174` | Now: the sweep recovers the node's own runs at start and those of dead nodes; an interrupted `task` step fails with `INTERRUPTED` instead of running again, other steps run again as documented in `workflow.md` |
| 4.4 | Medium, accepted | Fixed (documented) | A node cut off from Redis for more than the 5 s lease keeps running while another node takes the run over (checked; stated in the class comment) | `RunCluster.java:52-54, 64, 287, 385-432` | both nodes run tools for the same turn until the first reaches Redis again. The recorded design decision; now stated as a limit in `deployment.md`, with the history protected by 4.5 |
| 4.5 | Medium | Partly fixed | Chat history is saved as one whole text column with no version check | `SqlChatStores.java:73` | Now: each chat row carries a version and the save is conditional on it (`ChatSaveConflictException`), so the last writer no longer wins. Open: the whole log is still written on every save (`chat_log` upsert), so write volume grows with the square of the chat length |
| 4.6 | Medium | Fixed | No idle timeout on a streamed model response | `StreamingCall.java:60-64` | Now: `StreamingCall.IdleGuard` closes a body that sends no data for the idle timeout |
| 4.7 | Medium | Fixed | Per-chat run state is never removed from memory (checked: no `runs.remove`) | `AgentService.java:99`; up to 2,000 events per entry (`:46`) | Now: idle chats are evicted by a periodic sweep; their last seq is kept so a stream continues |
| 4.8 | Medium | Fixed | On one node, `close()` returns at once and runs are not stopped (checked) | `AgentService.java:965-966` | Now: `close()` cancels the running runs, fencing them on a cluster |
| 4.9 | Low | Open | Chat listing has no limit and `Tx.query` loads every row | `SqlChatStores.java:116-134`, `Tx.java:41-52` | a user with many chats makes slow, large responses |
| 4.10 | Low | Open | One Redis connection per subscribed stream, two streams per watched chat | `RedisClusterEvents.java:118`, `RunCluster.java:564-569` | the connection count grows with the watched chats |
| 4.11 | Low | Open | Retry backoff without jitter; migration probes read any `SQLException` as "column absent"; no MDC in logs | `RetryBudget.java:23`, `Schema.java:273-289` | synchronized retries; a transient error during migration is misread; logs cannot be correlated by user or chat |

Not verified: container and exec leak paths in the Docker sandbox, descendants of stdio MCP processes, the content of
the OpenTelemetry and Micrometer plugins, whether Docker-dependent tests skip silently without Docker.

## 4a. Setup wizard (`jllm-setup`)

The wizard is required to build a real setup: the defaults, `webSafe` and `cliSafe` are test configurations. It is
therefore part of the security boundary of every production installation and carries much of the enterprise case.
Read from `docs/getting-started/setup-wizard.md` and the module layout; its code was not read for this review. Its
audit is recorded in the "Security notes" of that page.

Strengths:

- It covers the whole first setup: store (files, SQLite, MySQL, PostgreSQL), sign-in mode and OIDC, model providers
  with a connection test, plugins, REST APIs and MCP servers with a reachability test, the Docker image catalog with
  digests, roles (tool patterns, sandbox kind, budget and limits) and users.
- Three security levels; "hardened" fills in the hardened configuration, and the review step lists every setting
  weaker than the level and asks to confirm each one.
- Sandbox kinds are chosen per role: `docker-isolated`, `docker-open`, `shared-local`, none.
- Apply is safe: the staged result is validated with jllm's own readers, the previous state is backed up (files or a
  SQL export) and restored when the write fails; nothing outside the draft is written before the review is confirmed.
- Secrets: provider keys are written only as `${ENV_VAR}` references, the SQL password is never written, an empty user
  password is refused.
- The wizard itself listens on loopback only and requires a random token per start on every call; the `Host` header is
  checked against DNS rebinding.
- It writes a SQL script and start scripts for the target database, with `jllm.sql.seed=false`, so the seed accounts
  of the defaults never exist in that deployment.
- 13 test classes (`ApplierTest`, `ReviewTest`, `PresetsTest`, `RunCommandTest`, `DockerProbeTest`, ...).

Gaps:

| # | Status | Gap | Evidence | Effect |
|---|---|---|---|---|
| 4a.5 | Partly fixed | The wizard stops at one instance: its run command never adds the Redis cluster, and the guide does not mention the token key or trusted proxies | `setup-wizard.md`, "Run command"; `deployment.md`, "Building the configuration" | the docs now state that the proxy, bind address, `JLLM_TOKEN_KEY` and Redis are set by hand from the deployment doc; they remain outside the review step |
| 4a.6 | Fixed | The wizard ships only in the release zip and its code was not part of the two audits | `setup-wizard.md`, "Security notes" | audited in December 2026: 2 Medium and 8 Low findings fixed, the rest accepted and listed. `wizards/run-setup.sh` starts it from source |
| 4a.4 | Stated | Flows, plugin download and later administration are outside the wizard | `setup-wizard.md`, "Not covered" | stated; the admin screens take over |

## 5. Build, CI and supply chain

Strengths:

- OWASP dependency-check runs on every push and pull request and fails on CVSS 7.0 or higher
  (`.github/workflows/ci.yml`, job `dependency-scan`); suppressions are in a reviewed file with reasons.
- Both container images are scanned with Trivy, failing on HIGH and CRITICAL (`supply-chain.yml`); the two ignored
  CVEs carry a written reachability argument (`.trivyignore`).
- CycloneDX SBOM with a build-provenance attestation on tags and weekly.
- Base images pinned by digest, with a check script (`docker/sandbox/check-digest.sh`); the PostgreSQL driver is
  fetched in the image build and verified against a SHA-256.
- Transitive versions with open CVEs are overridden above the Spring Boot BOM (netty, `pom.xml:184`).
- Signed publication to Maven Central with an explicit publish/deny list of modules.
- The main build runs on Linux, Windows and macOS; the GraalJS libraries and JDBC drivers are cached in every
  workflow, and the download scripts retry.

Gaps:

| # | Status | Gap | Evidence | Effect |
|---|---|---|---|---|
| 5.1 | Open | Sandbox isolation tests run only by hand | `sandbox-isolation.yml`: `workflow_dispatch` only | a regression of the seccomp profile is not caught by CI; the README says CI includes these tests |
| 5.2 | Open | Docker integration tests run nightly, not on pull requests | `docker-it.yml`: `schedule` and `workflow_dispatch` | a break is found the day after the merge |
| 5.3 | Fixed | Build and tests run on Linux only | `ci.yml` job `build`: matrix `ubuntu-latest`, `windows-latest`, `macos-latest` | Docker-dependent tests and the sandbox agent tests still run on Linux only |
| 5.5 | Open | No dynamic scan or load test in CI | `scripts/test/zap_baseline.py` and `load_test.py` exist, no workflow calls them | results are not reproducible evidence |
| 5.6 | Open | No automated dependency updates | no Dependabot or Renovate configuration | updates depend on the maintainer noticing a failed scan |
| 5.7 | Open | GitHub Actions referenced by tag | all `uses:` lines, for example `aquasecurity/trivy-action@v0.36.0`, `actions/cache@v4` | a moved tag runs foreign code in workflows that hold `id-token: write` |
| 5.8 | Open | License check is report-only | `supply-chain.yml`: "no failing policy yet" | a copyleft dependency can enter unnoticed |

State of the runs on GitHub (read through the GitHub API on 2026-12-18; nothing was started; not read again on
2026-12-19):

- CodeQL default setup is configured in the repository settings (Java, JavaScript, Python, Actions; on pull requests
  and weekly): every recent run is green. It is not visible in `.github/`, which is why a reader of the repository
  does not see it.
- Secret scanning and push protection are enabled.
- Docker integration tests: green every night on `main`. Supply chain: green on 2026-12-14. Sandbox isolation: four
  manual runs in December, all green, the last on 2026-12-13.
- CI: 21 of the last 25 runs green. The four failures:
  - two from Maven Central throttling the setup step (`curl` 429 on the MySQL driver; a plugin prefix that could not be
    resolved): `scripts/setup/setup.sh` downloaded on every run, without cache or retry (fixed, 5.10);
  - one from a cancelled matrix job;
  - one test failure, `FakeProviderPermissionMatrixTest.aDeniedMcpServerAndASingleDeniedMcpToolAreBlocked:209`: the
    test read the tool results by position and they arrived in another order (fixed, 5.11).
- The commit `9385155f` (322 files changed) had no test run in CI: its build stopped in the setup step.

CI gaps found there:

| # | Status | Gap | Evidence | Effect |
|---|---|---|---|---|
| 5.9 | Not re-checked | `main` has no branch protection and no ruleset | GitHub API: "Branch not protected" (2026-12-18) | a red CI does not stop a merge; the checks inform, they do not gate |
| 5.10 | Fixed | The setup step fails on Maven Central throttling | runs of 2026-12-17 and 2026-12-18 | Now: `actions/cache` on `.downloaded-libs/graal`, `mysql`, `postgres`; downloads retried in `fetch-sql-driver` and `fetch-graaljs` |
| 5.11 | Fixed | One permission test depends on the order of tool results | `FakeProviderPermissionMatrixTest.java:205-212` | Now matched by tool name |
| 5.12 | Open | Dependabot security updates are disabled | repository settings | see 5.6 |
| 5.13 | Open | `actions/checkout@v4` and `actions/setup-java@v4` target the deprecated Node.js 20 | warning in the run log | move to the current major versions when pinning by commit (5.7) |

## 6. Deployment and operations

Strengths:

- Web image: non-root fixed uid, read-only root file system, no secrets baked in, health check on a readiness
  endpoint (`docker/web/Dockerfile`).
- Compose stack: all capabilities dropped, `no-new-privileges`, required secrets fail at start when unset, only the
  proxy publishes ports, TLS at Caddy, PostgreSQL, optional Keycloak and LiteLLM profiles (`deploy/compose/compose.yaml`).
- Operations are documented as procedures: deployment, hardened configuration, backup and restore, alerting,
  observability, user removal and export.

Gaps (all stated in `docs/enterprise/roadmap-and-limits.md`):

| # | Status | Gap | Effect |
|---|---|---|---|
| 6.1 | Open | Multi-node tested with two nodes on one machine, not load-tested | capacity and failover at real scale are unknown |
| 6.2 | Fixed | Restore on PostgreSQL and MySQL covered only by a manual exercise | Now: `PostgresBackupRestoreTest` and `MysqlBackupRestoreTest` run round trip, restore over changes, refusals and rollback after a failure in Testcontainers, in the normal build where Docker answers |
| 6.3 | Fixed | The limits doc says sign-in lockout is the only rate limit, while per-role limits and an anonymous request limit exist | the limits doc now lists the sign-in lockout and the other limits |
| 6.4 | Open | One OIDC provider, no SAML, no SCIM, group mapping at sign-in only | deprovisioning in the IdP does not remove access until the session ends or an admin acts |
| 6.5 | Open | Network guard covers only `web_fetch` and `web_download` | MCP, REST and shell traffic need an egress proxy or firewall |
| 6.6 | Open | Workspace quota checked by a sweep, not enforced by the volume | a run can fill the disk between sweeps |
| 6.7 | Partly fixed | GraalJS is fetched by a setup script, not shipped | `fetch-graaljs` now reuses verified jars found in `lib-ext/` and retries downloads; no offline install procedure found in the docs |

## 7. Release and compatibility

| # | Status | Gap | Evidence | Effect |
|---|---|---|---|---|
| 7.1 | Open | No release notes | `RELEASE-NOTES.md` | an upgrade cannot be assessed without reading the history |
| 7.2 | Open | No compatibility policy for the library API | `RELEASE-NOTES.md`: "no compatibility shims"; tags went `v1.4.0` to `v2.3.0`, compose names `3.0.0` | an embedder of `jllm-harness` must expect source breaks at any release |
| 7.3 | Open | Only the latest release gets security fixes | `SECURITY.md` | a security fix forces taking every breaking change since |
| 7.4 | Open | No support channel besides one e-mail address, no response target | `SECURITY.md` | no commitment a risk owner can cite |

## 8. Documentation

Strengths:

- A full enterprise set exists: threat model with acceptance, security model, identity, governance and audit, pilot
  guide, legal templates.
- Limits are stated precisely and per feature; the README status table separates implemented, experimental and planned.
- The README, deployment, hardened configuration, pilot guide and securing pages now send a real setup through the
  wizard and say what it does not set.

Defects:

| # | Status | Defect | Evidence |
|---|---|---|---|
| 8.1 | Fixed | The committed coverage index showed 5.1% lines, most packages at 0% | `docs/coverage/README.md` regenerated: 84.8% lines (45,958 of 54,196) |
| 8.2 | Open | The contributing guide says the OWASP scan has no CI | `CONTRIBUTING.md:69` against `ci.yml` job `dependency-scan` |
| 8.3 | Open | The commit rules forbid placeholder subjects; the history uses them | `CONTRIBUTING.md` against `git log` ("Clauding", "Fix", "Runner cleanup"; since the review "Cleanup" three times, "Docs" twice) |
| 8.4 | Open | The README claims "CI with Docker sandbox isolation tests" | `README.md:281`; see 5.1 and 5.2 |

## 9. Code hygiene signals to follow up

Counts on tracked files only, at `9385155f`; each needs a read before it is called a defect.

- 84 `catch` clauses in main sources name the exception `ignored` or `ignore`; 52 catch `Exception` or `Throwable`.
- 54 of 670 test files call `Thread.sleep`.
- No `@Disabled` test.

## 10. Order of work

Done:

- Wizard: audit its code (4a.6).
- Flow engine: lock per run, cancellation check between steps, scheduled `expire`, recovery at start (4.1, 4.2, 4.3).
- Evict idle entries from `AgentService.runs`; idle timeout on model streams; stop runs in `close()` (4.6, 4.7, 4.8).
- Regenerate the coverage index (8.1).
- Cache and retry the setup downloads; fix the order-dependent permission test (5.10, 5.11).
- Automate the PostgreSQL and MySQL restore test; add an OS matrix to the main build (6.2, 5.3).
- State the split-run window in the deployment doc; add a version check to the chat save (4.4, 4.5 in part).
- Bring the rate-limit line of the limits doc in line with the code (6.3).

Remaining:

1. Run the sandbox isolation and Docker integration workflows on pull requests (5.1, 5.2); then the README claim of
   8.4 holds.
2. Protect `main` with the CI checks as required (5.9).
3. Write release notes from `v2.3.0` on and state a compatibility rule for `jllm-harness` and the SPI (7.1, 7.2).
4. Pin actions by commit, move to current major versions, and add Dependabot or Renovate (5.6, 5.7, 5.12, 5.13).
5. Make read deny rules cover `ls`, `glob` and `grep`; keep taint gating under an administrator `ALLOW` or document
   the exception (3.5, 3.6).
6. Append to the chat log instead of rewriting it on every save; add a limit to the chat listing (4.5, 4.9).
7. Fix the stale OWASP line of `CONTRIBUTING.md` (8.2).
8. Document an offline GraalJS install (6.7).

## 11. PoC analysis: internal and external use (2026-12-20, commit `0f2e653f`)

Method: three read-only code audits (HTTP surface and user isolation; sandbox and tool gate; operations, data and
identity), with every High and most Medium claims read again in the code. Nothing was built or run. On this branch,
on 2026-12-20, CI, CodeQL, Docker integration, sandbox isolation and supply chain were green on GitHub. The findings
of sections 3 to 8 keep their status; this section adds what the PoC reading found.

"Internal" means employees signing in through the company IdP. "External" means customers or partners over the
internet: untrusted users, hostile to each other.

### 11.1 Verdict

- **Internal use:** fit for a PoC, on Linux with the SQL store and Docker sandboxes, provided the setup items of 11.5
  are done by hand.
- **External use:** not fit as a product surface. User-to-user isolation holds, but there is no tenancy, no account
  lifecycle, no MFA, and approvals are answered by the same untrusted user.

### 11.2 Verified strong in code

- **Access control:** no cross-user hole found across chat, file, SSE, approval, flow, OAuth and plugin routes
  (`ApiInterceptor`, `Gate`, `Workflows`, `OAuthApi`, `PluginApi`). The gate fails closed on odd paths.
- **Sessions and CSRF:** 32-byte tokens stored hashed, a new token at sign-in, revoked on password change, disable and
  delete. CSRF uses Origin, `Sec-Fetch-Site` and SameSite=Strict.
- **Docker sandbox:** read-only root, all capabilities dropped, `no-new-privileges`, uid 1000, memory, CPU and pid
  limits. No host bind and no Docker socket on the web path; nothing shared across users (`ContainerRegistry:617-669`).
- **Sandbox `none`:** every file tool and `bash` refuses; there is no host fallback (`DisabledSandboxExecutor`,
  `RoutedSandboxExecutor`).
- **Web hardening:** stdio MCP, project settings and server instruction files are stripped on the web
  (`HarnessFactory`).
- **SSRF guard:** DNS is pinned (`GuardedResolverProvider`), every redirect hop is checked, IPv6-embedded IPv4 forms
  are covered (`AddressPolicy`).
- **Tool gate:** one choke point; `run_js`, sub-agents and flow tasks re-enter it. `run_js` is isolated by default and
  fails closed.
- **Secrets:** provider keys are environment references only; OAuth tokens are AES-GCM with rotation and a startup
  guard.

### 11.3 Gaps for the internal PoC

| # | Severity | Status | Gap | Evidence |
|---|---|---|---|---|
| 11.3.1 | High | Open | A user removed in the IdP keeps their session up to 7 days sliding, 30 absolute. No SCIM, back-channel logout or refresh; roles are mapped at sign-in only (extends 6.4) | `OidcApi`, `LoginSessionRepository:13` |
| 11.3.2 | High | Open | One chat run at a time per node by default (`serializeRuns` true, `maxParallel` 1). The wizard does not set it | `HarnessConfig:406`, `HarnessSettings:241`, `AgentService:156` |
| 11.3.3 | High | Stated | The compose image has no Docker CLI, no plugins and no GraalJS: Docker sandboxes, workflows and `run_js` need a derived image | `docker/web/Dockerfile`; `deployment.md:231` |
| 11.3.4 | Medium | Open | No metrics endpoint in the shipped jar: no actuator dependency, and the Micrometer starter is not in the image | `jllm-web/pom.xml` |
| 11.3.5 | Medium | Open | The audit misses user creation, password reset, provider and config changes, role-mapping changes and administrators reading chats | `AdminApi`, `ProviderAdminApi`, `ConfigAdminApi` |
| 11.3.6 | Medium | Open | The audit chain is unkeyed SHA-256 kept in the same table: a database writer can cut or recompute it. Only a SIEM copy would show it | `AuditChain:51-58`, `SqlAuditStore:203-215` |
| 11.3.7 | Medium | Open | 3.5 and 3.6 confirmed again in the code | `ToolExecutor:370`, `PermissionRules` |
| 11.3.8 | Medium | Open | The shipped seccomp and AppArmor profiles are applied only when configured; otherwise Docker's stock profile applies | `ContainerRegistry:644-649` |
| 11.3.9 | Low | Open | A user id `_global` is valid and equals the shared plugin-storage owner, so that user's personal flows are stored as global ones. Needs OIDC auto-provision and a chosen e-mail local part; read, not run | `UserRepository:18`, `PluginStorage:13`, `PluginStores:23` |
| 11.3.10 | Low | Open | `/api/content-warnings` shows server config paths to any signed-in user; `server.error.include-message=always` (see 3.9) | `ChatController:112`, `application.properties:26` |

### 11.4 Additional blockers for external use

- **No tenancy:** one flat user list with roles.
- **No account lifecycle:** no sign-up, invitation or password reset. Accounts come from an administrator or one OIDC
  provider.
- **No MFA:** local passwords need 8 characters, and there is no cap per login across addresses.
- **Approvals are not a boundary:** the untrusted user answers them, so containment rests on the role's tool list, the
  administrator's deny rules and the container.
- **Limits are unlimited until set:** budgets, role limits and the anonymous limiter. Nothing caps SSE streams per
  user.
- **Disk:** the workspace quota is a sweep every 5 minutes that blocks file-tool writes, not shell writes (see 6.6).
  There is no container cap per user.
- **`run_js` slots:** 4 concurrent scripts for the whole server, not per user (`JsSandbox:33`).
- **Data handling:** chats and audit are clear text in SQL, there is no self-service export or delete, and backups and
  the audit keep data of deleted users.
- **Project:** section 7 (no release notes, no compatibility rule, fixes on the latest release only), no external
  audit, one maintainer.

### 11.5 PoC setup beyond the wizard

- Build a derived image with the Docker CLI and a TLS `DOCKER_HOST`, a `plugins/` directory and GraalJS.
- Set `execution.maxParallel`.
- Set role budgets and limits, `anonymous-per-minute` and the trusted proxies.
- Shorten the session lifetime or set the role-mapping `maxAge`.
- Turn on the seccomp profile, the audit `onWriteFailure=fail` and the SIEM forwarder.
- Schedule backups with chats included, and back up PostgreSQL itself.
- Add actuator or an exporter if metrics are needed.

### 11.6 Module names

59 Maven modules: `core` 37, `plugins` 12, `frameworks` 6, `web` 2, `wizards` 2, `eval` 2, plus `jllm-cli`,
`jllm-web` and `jacoco`. Every directory with a pom is in the reactor, and the directory equals the artifactId for
every leaf module.

Inconsistencies:

- **Singular and plural:** `jllm-workflows` next to `jllm-workflow-web`.
- **Module in `core`, package in `web`:** `jllm-sql` uses `org.kendar.llm.web.sql`.
- **No `harness-` prefix:** `jllm-fs`, `jllm-webbrowse`, `jllm-mcp*` and `jllm-restapi` use the `harness.tools` or
  `harness.integration` packages.
- **Parent ids:** `jllm-core` and `jllm-plugins`, but `jllm-frameworks-group` and `jllm-web-group`.
- **Three things called web:** the `web/` directory (commons, backup), the root `jllm-web`, and the `web.spring`,
  `web.micrometer` and `web.otel` packages in `frameworks/`.
- **Eval runner location:** `jllm-eval-runner` is in `wizards/` and is not a setup wizard.
- **Module name against provider type:** `jllm-harness-llm-google` is type `gemini`;
  `jllm-harness-llm-openai-responses` is type `openaiGpt62`.
- **Split packages:** `harness.llm` spans 9 modules and `harness.context` 5. Fine with the shaded jar; rules out JPMS.

### 11.7 Documentation

| # | Status | Defect | Evidence |
|---|---|---|---|
| 11.7.1 | Open | The README links an evaluation history that no longer exists | `README.md:282`: `eval/jllm-eval/eval-results/history/INDEX.md` |
| 11.7.2 | Open | See 8.4: the sandbox isolation workflow is still manual only | `sandbox-isolation.yml` |

### 11.8 Large classes

Main sources over 600 lines, on tracked files, tests excluded (916 main Java files in total). Line count only: each
needs a read before a split is decided. Section 2 counted two classes over 1,000 lines at `9385155f`; there are three
now, and `AgentService` went from 975 to 1,143.

| Lines | Class | Module |
|---:|---|---|
| 1,482 | `ContainerRegistry` | `libs/core/jllm-harness-sandbox-docker` |
| 1,210 | `RemoteExecSandboxExecutor` | `libs/core/jllm-harness-sandbox-docker` |
| 1,143 | `AgentService` | `libs/core/jllm-harness-agent` |
| 865 | `AdminApi` | `libs/web/jllm-web-commons` |
| 828 | `RunCluster` | `libs/core/jllm-harness-agent` |
| 825 | `Main` | `jllm-cli` |
| 790 | `BackupService` | `libs/web/jllm-web-backup` |
| 788 | `Term` | `jllm-cli` |
| 772 | `JsRunner` | `docker/sandbox/jsrunner` |
| 771 | `FlowEngine` | `libs/plugins/jllm-workflows` |
| 752 | `HarnessCli` | `wizards/jllm-eval-runner` |
| 723 | `PathJail` | `libs/core/jllm-fs` |
| 704 | `SlashCommands` | `libs/core/jllm-harness` |
| 657 | `HarnessConfig` | `libs/core/jllm-commons` |
| 637 | `FileSystemAgentTools` | `libs/core/jllm-fs` |
| 633 | `ToolExecutor` | `libs/core/jllm-harness-agent` |
| 628 | `Checkpoints` | `libs/core/jllm-fs` |
| 620 | `Workflows` | `libs/plugins/jllm-workflows` |
| 619 | `OAuthApi` | `libs/web/jllm-web-commons` |
| 614 | `Applier` | `wizards/jllm-setup` |
| 610 | `ProjectTrustFilter` | `libs/core/jllm-harness` |
| 607 | `OpenAiCompatModelClient` | `libs/core/jllm-harness-llm-openai` |

Other languages:

| Lines | File | Module |
|---:|---|---|
| 1,416 | `sandbox-agent.py` | `libs/core/jllm-harness-sandbox-docker` |
| 980 | `runner-app.js` | `wizards/jllm-eval-runner` |
| 754 | `setup-roles.js` | `wizards/jllm-setup` |
