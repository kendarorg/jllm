# Enterprise-worthiness review

Date: 2026-12-18. Branch `reorganize261210`, commit `9385155f`.

## Scope and method

- Read-only inspection of sources, build files, workflows and docs. Nothing was built, run or tested.
- Excluded on request, not scored: single committer, no third-party review, large commits, coverage level.
- Sections 3 and 4 come from two code audits; the High findings and the items marked (checked) were re-read.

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

- Flow engine correctness: cancel does not stop a run, waiting deadlines are never enforced, runs are not recovered
  at start (4.1, 4.2, 4.3).
- A long-lived server leaks per-chat state and has no idle timeout on model streams (4.6, 4.7).
- CI gates nothing: `main` is unprotected, the head commit has no green test run, and the sandbox isolation tests
  are manual (5.1, 5.2, 5.9, 5.10).
- There is no release or compatibility contract for the artifacts on Maven Central (section 7).
- Multi-node and database restore are exercised by hand, at small scale (6.1, 6.2).

## 1a. Scores by part

Out of 10, for enterprise use of a real setup (wizard, SQL store). 10 means nothing to ask for; 5 means it works
but has open defects that matter in production. A score marked * rests on documentation or an audit report, not on
code read for this review. The scores are a reading of the findings of each section, not a measurement: a difference
of one point is noise.

| Part | Score | Why | Section |
|---|---:|---|---|
| Architecture and module structure | 9 | framework-free core, layering enforced by a test, ports with two implementations each | 2, 4 |
| Agent runtime and tool gate | 9 | one choke point that fails closed; sub-agents, scripts and flow tasks re-enter it | 3 |
| Security enforcement | 8 | several recorded hardening passes; two Medium points open (taint under `ALLOW`, read deny rules) | 3 |
| Sandboxing | 8 | hardened Docker kinds per role, path jail, seccomp and AppArmor profiles; confinement off Linux needs Docker | 3 |
| Identity and sign-in | 7 | careful OIDC and session code; one provider, no SAML, no SCIM, role mapping at sign-in only | 3, 6 |
| SQL persistence | 8 | prepared statements, versioned migrations under a lock; whole-blob chat save, unbounded listing | 4 |
| Multi-node | 6 | deliberate lease design with node-death takeover; split-run window accepted, tested on two nodes only | 4, 6 |
| Long-running server behaviour | 6 | bounded queues, retries and timeouts; per-chat state never evicted, no stream idle timeout | 4 |
| Flow engine | 5 | durable journal and step model; cancel, waiting deadlines and recovery at start are not wired | 4 |
| Setup wizard * | 7 | covers the whole first setup with a review and a safe apply; one instance only, code not audited | 4a |
| Deployment artefacts | 8 | non-root read-only image, hardened compose stack, health probes | 6 |
| Supply chain | 8 | dependency and image scans that fail the build, SBOM with attestation, CodeQL, secret scanning; actions by tag, Dependabot off | 5 |
| CI | 6 | broad workflows, mostly green; `main` unprotected, setup step fails on throttling, isolation tests manual, Linux only | 5 |
| Tests | 8 | 3,644 tests, real databases and Redis, adversarial cases; 54 files sleep, one order-dependent security test | 4, 5, 9 |
| Audit and observability * | 7 | hash-chained audit, OpenTelemetry, Micrometer, alerting guide; no correlation context in logs | 4 |
| Backup and restore * | 6 | checksums, dry run, rollback point; PostgreSQL and MySQL restore only exercised by hand | 6 |
| Documentation | 8 | complete enterprise set with candid limits; a few stale statements | 8 |
| Release and compatibility | 3 | no release notes, no compatibility rule, fixes on the latest release only | 7 |
| **Overall** | **7** | strong engineering and security core; flows, CI gating and the release contract hold it back | 1 |

## 2. Size and structure (measured)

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
  `AgentService` at 975.
- 5 `TODO`/`FIXME`/`XXX`/`HACK` lines in main sources; 670 test files, none `@Disabled`.
- Provider, sandbox, MCP, context and store code are separate modules with `-test` support modules
  (`jllm-harness-llm-test`, `jllm-harness-sandbox-test`, `jllm-mcp-test`); Spring is confined to `frameworks/` starters.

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

| # | Severity | Finding | Evidence | Scenario |
|---|---|---|---|---|
| 3.5 | Medium, to decide | An administrator `ALLOW` on a tool skips taint gating | `ToolExecutor.java:352-354, 370`; no statement found in the docs | injected web content triggers an allow-listed tool with side effects, without a prompt. Either intended (then state it in the security model) or to change |
| 3.6 | Medium, to verify | A `read_file(...)` deny rule does not cover `ls`, `glob`, `grep` or `bash` | `PermissionRules.java:169-174` | a file denied for reading is read through `grep` (not traced end to end) |
| 3.8 | Low | PBKDF2-SHA256 at 210,000 iterations | `PasswordHasher.java:32` | below current OWASP guidance |
| 3.9 | Low | The CSP allows `'unsafe-eval'`; `server.error.include-message=always` | `SecurityHeadersFilter.java:21`, `application.properties:26` | weaker XSS containment; internal messages reach clients |
| 3.10 | Low | Input changed by a pre-hook is not validated again against the schema | `ToolExecutor.java:214` | a faulty hook passes malformed input to a tool |

Not verified: REST tool base-URL authority (no address policy in `RestApiToolProvider`), `FilesApi` and `OAuthApi`
internals, audit tamper evidence, the log redaction pattern set, the backup module.

## 4. Architecture, persistence, cluster, resilience

Source: a read-only code audit. Items marked (checked) were re-read for this review; the rest are as reported by the
audit and carry its file references.

Strengths:

- The core has no application framework: no Spring import in `core/*/src/main`; core dependencies are Jackson, SLF4J,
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

| # | Severity | Finding | Evidence | Scenario |
|---|---|---|---|---|
| 4.1 | High | A cancelled flow run is not stopped: `cancel` saves `CANCELLED`, the walking thread never checks it and saves its own record; there is no lock per run (cancel path checked) | `FlowEngine.java:183-190, 209, 239` | a cancelled run goes on and ends "completed"; two answers at the same time walk one run twice |
| 4.2 | High | Flow waiting deadlines are never enforced: `FlowEngine.expire` has no caller in main sources (checked) | `FlowEngine.java:167` | a question with a waiting time waits for ever |
| 4.3 | High | Flow runs in progress at a crash are not recovered at start; a step interrupted mid-way runs again on the next `proceed` | `FlowEngine.java:137-144`, `WorkflowWebPlugin.java:174` | the README states "runs resume after restarts"; they resume only when someone calls the API, and the interrupted step is repeated |
| 4.4 | Medium, accepted | A node cut off from Redis for more than the 5 s lease keeps running while another node takes the run over (checked; stated in the class comment) | `RunCluster.java:52-54, 64, 287, 385-432` | both nodes run tools for the same turn until the first reaches Redis again. This is the recorded design decision (no lapse or token fencing); it must be in the deployment doc as a limit |
| 4.5 | Medium | Chat history is saved as one whole text column with no version check | `SqlChatStores.java:73` | under 4.4 the last writer wins; write volume grows with the square of the chat length |
| 4.6 | Medium | No idle timeout on a streamed model response | `StreamingCall.java:60-64` | a provider that stalls mid-stream holds the run and its slot until a user cancels (rests on the JDK request timeout not covering the body) |
| 4.7 | Medium | Per-chat run state is never removed from memory (checked: no `runs.remove`) | `AgentService.java:99`; up to 2,000 events per entry (`:46`) | memory grows with every chat touched until restart |
| 4.8 | Medium | On one node, `close()` returns at once and runs are not stopped (checked) | `AgentService.java:965-966` | runs in progress are abandoned at shutdown |
| 4.9 | Low | Chat listing has no limit and `Tx.query` loads every row | `SqlChatStores.java:108`, `Tx.java:41-52` | a user with many chats makes slow, large responses |
| 4.10 | Low | One Redis connection per subscribed stream, two streams per watched chat | `RedisClusterEvents.java:118`, `RunCluster.java:564-569` | the connection count grows with the watched chats |
| 4.11 | Low | Retry backoff without jitter; migration probes read any `SQLException` as "column absent"; no MDC in logs | `RetryBudget.java:23`, `Schema.java:273-289` | synchronized retries; a transient error during migration is misread; logs cannot be correlated by user or chat |

Not verified: container and exec leak paths in the Docker sandbox, descendants of stdio MCP processes, the content of
the OpenTelemetry and Micrometer plugins, whether Docker-dependent tests skip silently without Docker.

## 4a. Setup wizard (`jllm-setup`)

The wizard is required to build a real setup: the defaults, `webSafe` and `cliSafe` are test configurations. It is
therefore part of the security boundary of every production installation and carries much of the enterprise case.
Read from `docs/getting-started/setup-wizard.md` and the module layout; its code was not audited.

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
- The wizard itself listens on loopback only and requires a random token per start on every call.
- It writes a SQL script and start scripts for the target database, with `jllm.sql.seed=false`, so the seed accounts
  of the defaults never exist in that deployment.
- 13 test classes (`ApplierTest`, `ReviewTest`, `PresetsTest`, `RunCommandTest`, `DockerProbeTest`, ...).

Gaps:

| # | Gap | Evidence | Effect |
|---|---|---|---|
| 4a.5 | The wizard stops at one instance: its run command never adds the Redis cluster, and the guide does not mention the token key or trusted proxies | `setup-wizard.md`, "Run command" | a multi-node or proxied installation is finished by hand from the deployment doc, outside the review step |
| 4a.6 | The wizard ships only in the release zip and its code was not part of the two audits | `setup-wizard.md`, first paragraph | the component every real setup passes through has the least review evidence in this document |
| 4a.4 | Flows, plugin download and later administration are outside the wizard | `setup-wizard.md`, "Not covered" | stated; the admin screens take over |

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

Gaps:

| # | Gap | Evidence | Effect |
|---|---|---|---|
| 5.1 | Sandbox isolation tests run only by hand | `sandbox-isolation.yml`: `workflow_dispatch` only | a regression of the seccomp profile is not caught by CI; the README says CI includes these tests |
| 5.2 | Docker integration tests run nightly, not on pull requests | `docker-it.yml`: `schedule` and `workflow_dispatch` | a break is found the day after the merge |
| 5.3 | Build and tests run on Linux only | `ci.yml` job `build`: `ubuntu-latest`; only the launcher job has an OS matrix | Windows and macOS behaviour (path jail, scripts) is not verified by CI |
| 5.5 | No dynamic scan or load test in CI | `scripts/test/zap_baseline.py` and `load_test.py` exist, no workflow calls them | results are not reproducible evidence |
| 5.6 | No automated dependency updates | no Dependabot or Renovate configuration | updates depend on the maintainer noticing a failed scan |
| 5.7 | GitHub Actions referenced by tag | all 26 `uses:` lines, for example `aquasecurity/trivy-action@v0.36.0` | a moved tag runs foreign code in workflows that hold `id-token: write` |
| 5.8 | License check is report-only | `supply-chain.yml`: "no failing policy yet" | a copyleft dependency can enter unnoticed |

State of the runs on GitHub (read through the GitHub API on 2026-12-18; nothing was started):

- CodeQL default setup is configured in the repository settings (Java, JavaScript, Python, Actions; on pull requests
  and weekly): every recent run is green. It is not visible in `.github/`, which is why a reader of the repository
  does not see it.
- Secret scanning and push protection are enabled.
- Docker integration tests: green every night on `main`. Supply chain: green on 2026-12-14. Sandbox isolation: four
  manual runs in December, all green, the last on 2026-12-13.
- CI: 21 of the last 25 runs green. The four failures:
  - two from Maven Central throttling the setup step (`curl` 429 on the MySQL driver; a plugin prefix that could not be
    resolved): `scripts/setup/setup.sh` downloads on every run, without cache or retry;
  - one from a cancelled matrix job;
  - one test failure, `FakeProviderPermissionMatrixTest.aDeniedMcpServerAndASingleDeniedMcpToolAreBlocked:209`: the
    test reads the tool results by position and they arrived in another order. The commit changed no code, so it is a
    test that depends on ordering, not a permission bypass.
- The head commit `9385155f` (322 files changed) has no test run in CI: its build stopped in the setup step.

CI gaps found there:

| # | Gap | Evidence | Effect |
|---|---|---|---|
| 5.9 | `main` has no branch protection and no ruleset | GitHub API: "Branch not protected" | a red CI does not stop a merge; the checks inform, they do not gate |
| 5.10 | The setup step fails on Maven Central throttling | runs of 2026-12-17 and 2026-12-18 | red builds without a code cause; the head commit is untested in CI. Cache `.downloaded-libs` and the drivers, and retry downloads |
| 5.11 | One permission test depends on the order of tool results | `FakeProviderPermissionMatrixTest.java:205-212` | an intermittent red on a security test teaches to ignore it; match results by tool name |
| 5.12 | Dependabot security updates are disabled | repository settings | see 5.6 |
| 5.13 | `actions/checkout@v4` and `actions/setup-java@v4` target the deprecated Node.js 20 | warning in the run log | move to the current major versions when pinning by commit (5.7) |

## 6. Deployment and operations

Strengths:

- Web image: non-root fixed uid, read-only root file system, no secrets baked in, health check on a readiness
  endpoint (`docker/web/Dockerfile`).
- Compose stack: all capabilities dropped, `no-new-privileges`, required secrets fail at start when unset, only the
  proxy publishes ports, TLS at Caddy, PostgreSQL, optional Keycloak and LiteLLM profiles (`deploy/compose/compose.yaml`).
- Operations are documented as procedures: deployment, hardened configuration, backup and restore, alerting,
  observability, user removal and export.

Gaps (all stated in `docs/enterprise/roadmap-and-limits.md`):

| # | Gap | Effect |
|---|---|---|
| 6.1 | Multi-node tested with two nodes on one machine, not load-tested | capacity and failover at real scale are unknown |
| 6.2 | Restore on PostgreSQL and MySQL covered only by a manual exercise | SQL is the store of a real setup, and its two server databases have the weakest restore evidence |
| 6.3 | The limits doc says sign-in lockout is the only rate limit, while per-role limits and an anonymous request limit exist (`RoleLimits`, `RateLimiter`, `AnonymousLimitInterceptor`, history section 27) | the doc undersells the code; which requests of a signed-in user are limited was not traced |
| 6.4 | One OIDC provider, no SAML, no SCIM, group mapping at sign-in only | deprovisioning in the IdP does not remove access until the session ends or an admin acts |
| 6.5 | Network guard covers only `web_fetch` and `web_download` | MCP, REST and shell traffic need an egress proxy or firewall |
| 6.6 | Workspace quota checked by a sweep, not enforced by the volume | a run can fill the disk between sweeps |
| 6.7 | GraalJS is fetched by a setup script, not shipped | air-gapped installs need an extra, undocumented-for-offline step |

## 7. Release and compatibility

| # | Gap | Evidence | Effect |
|---|---|---|---|
| 7.1 | No release notes | `RELEASE-NOTES.md` | an upgrade cannot be assessed without reading the history |
| 7.2 | No compatibility policy for the library API | `RELEASE-NOTES.md`: "no compatibility shims"; tags went `v1.4.0` to `v2.3.0`, compose names `3.0.0` | an embedder of `jllm-harness` must expect source breaks at any release |
| 7.3 | Only the latest release gets security fixes | `SECURITY.md` | a security fix forces taking every breaking change since |
| 7.4 | No support channel besides one e-mail address, no response target | `SECURITY.md` | no commitment a risk owner can cite |

## 8. Documentation

Strengths:

- A full enterprise set exists: threat model with acceptance, security model, identity, governance and audit, pilot
  guide, legal templates.
- Limits are stated precisely and per feature; the README status table separates implemented, experimental and planned.

Defects:

| # | Defect | Evidence |
|---|---|---|
| 8.1 | The committed coverage index shows 5.1% lines (2,158 of 42,052), most packages at 0% | `docs/coverage/README.md`, linked from the README "Quality" section; it is a partial run and contradicts the real figure |
| 8.2 | The contributing guide says the OWASP scan has no CI | `CONTRIBUTING.md` against `ci.yml` job `dependency-scan` |
| 8.3 | The commit rules forbid placeholder subjects; the history uses them | `CONTRIBUTING.md` against `git log` ("Clauding", "Fix", four times "Runner cleanup") |
| 8.4 | The README claims "CI with Docker sandbox isolation tests" | see 5.1 and 5.2 |

## 9. Code hygiene signals to follow up

Counts on tracked files only; each needs a read before it is called a defect.

- 84 `catch` clauses in main sources name the exception `ignored` or `ignore`; 52 catch `Exception` or `Throwable`.
- 54 of 670 test files call `Thread.sleep`.
- No `@Disabled` test.

## 10. Order of work

1. Wizard: audit its code, since every real setup passes through it (4a.6).
2. Flow engine: a lock per run, a cancellation check between steps, a scheduled call of `expire`, recovery of
   running runs at start (4.1, 4.2, 4.3).
3. Evict finished entries from `AgentService.runs`; add an idle timeout on model streams; stop runs in `close()` on
   one node (4.6, 4.7, 4.8).
4. Run the sandbox isolation and Docker integration workflows on pull requests (5.1, 5.2).
5. Regenerate or remove the coverage index (8.1).
6. Protect `main` with the CI checks as required; cache and retry the setup downloads; fix the order-dependent
   permission test (5.9, 5.10, 5.11).
7. Pin actions by commit and add Dependabot or Renovate (5.6, 5.7).
8. Write release notes from `v2.3.0` on and state a compatibility rule for `jllm-harness` and the SPI (7.1, 7.2).
9. Make read deny rules cover `ls`, `glob` and `grep`; keep taint gating under an administrator `ALLOW` or document
    the exception (3.5, 3.6).
10. Automate the PostgreSQL and MySQL restore test; add an OS matrix to the main build (6.2, 5.3).
11. State the split-run window of 4.4 in the deployment doc; add a version check to the chat save (4.5).
12. Bring the rate-limit line of the limits doc in line with the code (6.3).
