# TODO

NO RETROCOMPATIBILITY

This file directs the execution of everything open. Its sources are the plans in this folder and the items below; GitHub
issues are not a source and are ignored here. Items marked *(review)* come from an earlier security review and must be
re-checked against the code before work starts.

Plans: [litellm](litellm.md), [backup-restore](backup-restore.md), [secdoc](secdoc.md), [saml](saml.md), [evalfolder](evalfolder.md),
[harborswe](harborswe.md), [enterprise](enterprise.md). A plan's tasks are not repeated here, only their place in the order. Every decision that
shaped a step is written in the step as **Decided**, and in the owning plan.

## Rules

- Take the first step that is open (`[ ]`) and whose `needs` are all done. One step per run. `[~]` in progress, `[x]` done.
- A step is done only when code, tests and docs are updated, and its box is ticked here and in its plan.
- Never commit or push (the user does). Never add git hooks.
- Builds and tests that use no LLM and no Docker are fine; none while a model eval runs.
- Code and tests must build and pass on Windows, Linux and macOS.
- Fix code, not checks; change a test only when the test is provably wrong.
- No compatibility overloads or shims: change signatures and fix the callers.
- Plans and this file never reference each other's "TODO" sections from outside `plans/`.

## Order of execution

### Phase 1: sandbox and pilot blockers
Done (see the done log); the sandbox is documented in `docs/guides/sandbox.md`. Open leftover, none scheduled: the
session revoke attaches its step to `UserLifecycle` (phase 3).

### Open evolution: shared counters (Redis)
Rate-limit counters (`RateLimiter` interface, default `InMemoryRateLimiter`) and the per-node abuse state (limit hit and
usage tallies in `RateLimits`, `LoginThrottle` lockouts, the kill-switch views of `RunsSwitch` and `DisabledUsers` between
polls) are per node and in memory. Evolution: a Redis-backed `RateLimiter` (atomic token bucket in a Lua script, TTL per
bucket, `forgetOwner` by key prefix) selected by a setting, so several nodes share one count; then move the hit and
usage tallies and the lockouts behind the same shared store, and let the kill switches propagate through it instead of
the settings poll. Needs: a decision on the Redis client dependency and on fail-open or fail-closed when Redis is down.

### Phase 2: model access
Per-user credentials, the provider admin API/UI and the per-user model keys and limits are done.

**Decided for this phase**
- No audit store. Credential source per call goes through hooks/events and the request metadata.

**Steps**
- [ ] P2.2 Provider subscription logins (the `OAuthLogin` ServiceLoader and generic logins exist; vendor-specific ones missing);
  check each vendor's terms for third-party clients first.
- Not planned, kept in mind: provider-side limits on per-user keys; an in-JLLM daily token cap (needs per-provider prices);
  other gateways (Envoy AI Gateway, Kong, Portkey).

### Phase 3: settings backup
Plan: [backup-restore](backup-restore.md). After phases 1 and 2 so the archive covers the final role settings, backup
records, role-mapping options and providers.

**Decided for this phase**
- No audit store: the restore entry (who, when, archive checksum, result) goes through hooks/events.
- Single node: maintenance-mode polling across nodes is not needed for the pilot.
- Revoking sessions of removed users is a step of the `UserLifecycle` service.

**Steps**
- [ ] P3.1 Backup/restore of all web settings with maintenance mode (plan tasks).

### Phase 5: operations
No dependencies on each other.
- [ ] P5.2 Backup/restore of chat workspaces and files (not in the settings backup); design in [enterprise](enterprise.md) D4.
- [x] P5.4 Rate limiting: replaced by E11 (per-role `limits` applied per user, default 0; [enterprise](enterprise.md) D3).
- [x] P5.5 TLS termination recipe for the front end: `docs/enterprise/deployment.md` (TLS termination), Caddy in `deploy/compose` ([enterprise](enterprise.md) E3).
- [x] P5.7 Per-user tool-call counts / sandbox time: replaced by E11 ([enterprise](enterprise.md) D3).

### Phase 5b: hardening 6 follow-ups
Left over from the hardening-6 work,
from [issue #31](https://github.com/kendarorg/jllm/issues/31) and from an external readiness review *(review)*:
- [ ] H6.1 Owner: full `mvn test` with coverage, first CI run, branch protection and required checks on `main`, signed
  commits; check whether `PermissionRulesPathTest.symlinkIntoDeniedDirIsResolved` also fails on `main` (WSL `/mnt/c`).
- [ ] H6.2 TLS tests against a real remote Docker host: expiry and rotation, daemon restart, network interruption,
  concurrent create and cleanup, IPv4 and IPv6 bind, `allowedClients` drop, rootless Docker, escape attempts.
- [ ] H6.5 **Decided: deferred.** Mutual TLS. Revisit when daemons are reachable from outside a private network, or a
  leaked token must not be enough; client certificate rotation joins the certificate rotation already done.
- [ ] H6.6 Least privilege for the Docker API credentials (they control every sandbox host and all users' containers).
- [ ] H6.7 Stronger isolation: runtime selection beyond `sandbox.docker.runtime` (gVisor and Kata work through it);
  Sysbox and userns-remap are still open.
- [ ] H6.8 Kubernetes backend for the sandbox.
- [ ] H6.10 Durable audit store ([enterprise](enterprise.md) D2: interface, file and SQL stores) (immutable records, actor, tool calls, approvals, admin changes, retention) and SIEM
  export; today only hooks and events.
- [ ] H6.11 Per-user quotas, token budgets and model spend limits (with P5.4).
- [ ] H6.12 Supply chain: signed images and artifacts, provenance, failing license policy (image scan, SBOM, license
  report and OWASP scan exist in CI).
- [ ] H6.13 Backup of settings, users, roles and workspaces with a tested restore (with P5.2), encryption and retention.
- [~] H6.14 Independent penetration test, threat model, multi-instance failure test, disaster recovery exercise,
  incident response procedure, written security acceptance criteria. Partial: threat model, acceptance criteria and IR
  outline written (`docs/enterprise/threat-model-and-acceptance.md`); pen test, DR exercise and multi-instance failure
  test still open.

### Phase 5c: settings and provider follow-ups
- [ ] F3 The provider admin lock covers one JVM: two nodes on the same SQL database can race on `providers`. The sink
  `onChange` is not wired for other nodes: they see changes only after `sink.reload()` and a restart.
- [ ] F5 `HarnessFailure`: switch the boundaries (REST error mapping, tool dispatch, agent loop, `StepRunner`) to
  `instanceof HarnessFailure`. Minor gap: the exception hierarchy enforcement tests do not cover `jllm-pdf`,
  `jllm-trace`, `jllm-otel`, `jllm-micrometer`, `jllm-js`, `jllm-docs`, the Spring starters and `jllm-cli`.
- LiteLLM: real-proxy verification and smoke test, see [litellm](litellm.md).

### In parallel, any time
- [ ] [secdoc](secdoc.md): documentation of how authentication and authorization fit together. Tasks 0-2 now (current
  behaviour, SAML via broker); task 3 after phases 1 and 3.
- [ ] [saml](saml.md): remaining doc fixes (stale "no SAML" lines, Keycloak broker note); folds into secdoc.
- Eval track, independent of the above, never during a model eval:
  - [ ] [evalfolder](evalfolder.md) + [harborswe](harborswe.md): layout and common helpers done; open: the `eval/jllm-swe`
    and `eval/jllm-harbor` runners. **Decided:** the hard cost cap lives in the runner only (`eval/common/budget.py`),
    `jllm-cli` stays unchanged.

### Phase 6: features (not scheduled)
Taken from `docs/enterprise/roadmap-and-limits.md` and the harness comparison.
- [ ] P6.2 **Messaging gateway** (Telegram, Discord, Slack, WhatsApp) as a separate module, e.g. `jllm-gateway`: map a
  chat to a `chatId`, relay approvals, allow-listed users only, split long answers, `steer` / `followUp` during a run.
- [ ] P6.3 **Browser automation** tool set (Playwright) inside the sandbox; output through the sanitizer and taint
  gating; state-changing actions need approval; screenshots need image input in the model clients (also missing).
- [ ] P6.4 **Custom prompt templates**: markdown files as slash commands with `$1`, `$@` placeholders, user and project
  level, same clash rules as skills and plugin commands.
- [ ] P6.5 Image input in model clients.
- [ ] P6.6 `run_js` limits tuned with eval data.
- [ ] P6.7 Web host: call `AgentHarnessBuilder.verificationSource` in `HarnessFactory` (drift watching is CLI-only today).
- [ ] P6.8 Shell-change undo inside the Docker sandbox (host work dirs only today).
- [ ] P6.10 Run the workflow editor JS (checklist step form) in a browser; pin agent-level model overrides on resume.

## Known limits (accepted, tracked in the docs)

Default sandbox has no isolation; a full sign-in throttle table (10,000 locked keys) refuses every new sign-in, by decision (fail closed); MCP stdio servers on the CLI run as the JVM user, accepted by decision (the web ignores them); path-jail
residual race on Windows; flow `who` label shown, not enforced; file mode is a single instance; one web node; no
external security audit; SCIM not planned. See `docs/enterprise/roadmap-and-limits.md`.

## Done log

Completed steps, newest first, with the date. Completed plans are deleted from this folder.

- 2026-12-03: provider selection (explicit provider, stored `defaultProvider`, no silent default in CLI and web; unknown default fails startup); web provider admin writes through `SettingsSink` (`StoredProviders`); LiteLLM follow-ups (separate master key allowlist, async key creation with 5 s timeout, budget error in 200 bodies); `HarnessException`/`HarnessFailure` root with enforcement tests; fake-provider integration tests (permission matrix, safety, robustness); `docs/reference/settings-hierarchy.md`; `MainTest` and `RoleEditor.js` fixes. Left: phase 5c.
- 2026-12-03: phase 5c F1, F2, F4: web `execution`/`loop` limits stored in the `SettingsSink` (`StoredLimits`, whole
  sections, first write copies the effective section, cleared keys stored as null; `limits()`, `settings()` and the
  run-time `GlobalLimits` read the merge); `PUT /settings` all or nothing (checked first, document and sink sections
  restored on a failed write); `reloadProviders(list, defaultProvider)`: the active model follows the default (or a
  server started with none gets one), a model chosen apart stays, an unknown default is refused before any change;
  `PUT /api/admin/providers/_default` applies live; deleting the default provider clears the default.
- 2026-12-02: hardening 6 follow-ups: in-place rotation of generated certificates (`/rotate-cert`, also while busy and from the idle sweep), reload of operator certificates from disk with an expiry warning at 14 days, daemon `/health` reports `certNotAfter`; shared sandbox registry (`SandboxLeaseStore`, SQL table `sandbox_leases`, any node serves any container, 10 s retry on contention); `sandbox.docker.runtime`, `seccompProfile` and `apparmorProfile` options; `HarnessConfig.Docker` builder as the one construction point; CI workflows (`docker-it`, `supply-chain`: SBOM, Trivy, license report); threat model, acceptance criteria and incident response (`docs/enterprise/threat-model-and-acceptance.md`); docs say sticky routing is needed only while a run is in flight. Not run: full build and coverage, the MySQL and PostgreSQL lease queries, the workflows, a real remote Docker host. Left: H6.1, H6.2, H6.5-H6.8, H6.10-H6.14.
- 2026-12-01: hardening 6 steps 1-7: plain-TCP Docker API and open `allowedClients` refused by default, certificate lifetime `max(retention, 90)` days with rotation before a command, daemon connection cap, idle timeout and body limits, TLS tests, stale TLS docs fixed, CI workflow, sandbox image script. Left: phase 5b.

- 2026-12-01: sandbox hardening finished (plan `sandbox_hard`, removed; docs `docs/guides/sandbox.md`): `Layout` split
  from the runners, `LocalSandboxExecutor` and the daemon runner `RemoteExecSandboxExecutor` (standard and hardened
  profiles, scope `chat` | `user`), `SandboxFactory`, per-role sandbox kind, limits and clean-up policy, allowed images
  (digest-pinned default), docker host allowlist with per-user override, `BigFilesStorage` and SQL backup records
  (zip plus `docker commit` image, retention), `UserLifecycle` with optional user expiry and its sweep, per-user allowed
  scopes and picker, tarball download permission, scope-change migration, `run_js` jail root check, cross-platform mount
  paths, `AUDIT` hook events and sandbox metrics (Micrometer adapter), orphan sweep over every allowlisted host.
  Decisions: shell writes over a workspace quota are not blocked (documented); the CLI raises no sandbox events
  (documented). Left: the session revoke step (phase 3).

- 2026-11-30: LLM provider authentication (per-user key or OAuth login per provider, shared OAuth login or service token,
  `fast` provider, caller scope, fallback chain, admin and user UI, per-user metrics). Docs:
  `docs/guides/provider-auth.md`. Plans removed. Restrict the shared login to chosen users or roles: done (`oauth.sharedAllow`, 2026-12-03).
- 2026-11-30: agent loop hardening: frozen verification config with drift report, opt-in structured completion
  result, cancel is not failure, shell-change undo (opt-in), plan-first mode (opt-in); tracing (`jllm-trace`,
  `jllm-otel`, `jllm-micrometer` plugins and their Spring starters); workflows: resume pins the recorded settings and
  the `checklist` task-loop step.
- 2026-11-29: security fixes (folder trust, `ConfigProvider` virtual web config, `shared-local` sandbox, env stripping,
  unattended runs, auth hardening, OWASP profile, `SECURITY.md`). Plan removed.
- 2026-11-27: decisions D1-D12 answered and written into the steps and plans.
- 2026-11-27: DNS pinning for the SSRF guard; role settings map and versioned SQL schema migration; writable settings
  sink (`SettingsSink`); IdP group-to-role mapping (docs `docs/enterprise/idp-role-mapping.md`). Their plans are removed.
