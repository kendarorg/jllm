# TODO

NO RETROCOMPATIBILITY

This file directs the execution of everything open. Its sources are the plans in this folder and the items below; GitHub
issues are not a source and are ignored here. Items marked *(review)* come from an earlier security review and must be
re-checked against the code before work starts.

Plans: [litellm](litellm.md), [backup-restore](backup-restore.md),
[docker-agent-tls](docker-agent-tls.md), [secdoc](secdoc.md), [saml](saml.md), [evalfolder](evalfolder.md),
[harborswe](harborswe.md). A plan's tasks are not repeated here, only their place in the order. Every decision that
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
Done (see the done log); the sandbox is documented in `docs/guides/sandbox.md`. Open leftovers, none scheduled: the
LiteLLM key delete and the session revoke attach their steps to `UserLifecycle` (phases 2 and 3).

### Phase 2: model access
Plan: [litellm](litellm.md). Per-user credentials and the provider admin API/UI are done; the key delete on user
removal attaches to the `UserLifecycle` service.

**Decided for this phase**
- The ops team runs and pins the LiteLLM proxy; documented, jllm ships no bundle.
- The LiteLLM virtual key is provisioned only (no pasting); other providers allow own keys (done).
- No audit store. Credential source per call goes through hooks/events and the request metadata.

**Steps**
- [ ] P2.1 LiteLLM integration: role limits, key provisioner, budget error mapping, `/providers`, docs (open plan tasks).
- [ ] P2.2 Provider subscription logins (the `OAuthLogin` ServiceLoader and generic logins exist; vendor-specific ones missing);
  check each vendor's terms for third-party clients first.
- Not planned, kept in mind: provider-side limits on per-user keys; an in-JLLM daily token cap (needs a price table);
  other gateways (Envoy AI Gateway, Kong, Portkey).

### Phase 3: settings backup
Plan: [backup-restore](backup-restore.md). After phases 1 and 2 so the archive covers the final role settings, backup
records, role-mapping options and LiteLLM keys and providers.

**Decided for this phase**
- No audit store: the restore entry (who, when, archive checksum, result) goes through hooks/events.
- Single node: maintenance-mode polling across nodes is not needed for the pilot.
- Revoking sessions of removed users is a step of the `UserLifecycle` service.

**Steps**
- [ ] P3.1 Backup/restore of all web settings with maintenance mode (plan tasks).

### Phase 4: remote Docker TLS
Plan: [docker-agent-tls](docker-agent-tls.md). After phase 1, where the per-user `docker_host` makes remote hosts a normal
setup. Until then the interim documentation is "SSH tunnel or trusted network only".

**Decided for this phase**
- The agent certificate and key are generated with openssl inside the container; the key never leaves it, jllm reads
  only the certificate and its fingerprint.

**Steps**
- [ ] P4.1 TLS (and optional mutual TLS) in the in-container sandbox daemon, certificate lifecycle, private bind address
  (plan tasks 1-6).

### Phase 5: operations
No dependencies on each other.
- [x] P5.1 Document the single-node limit in the sandbox guide.
- [ ] P5.2 Backup/restore of chat workspaces and files (not in the settings backup).
- [ ] P5.3 Importer of an existing `webauth/` folder into the SQL store.
- [ ] P5.4 Rate limiting beyond the sign-in lockout (per user/address request limits).
- [ ] P5.5 TLS termination recipe for the reference front end (only a one-line mention exists).
- [ ] P5.7 Per-user tool-call counts / sandbox time (revisit on abuse).

### Phase 5b: hardening 6 follow-ups
Plan: [harden6](harden6.md) (steps 1-7 implemented, awaiting the owner's full test and coverage run). Left over from it,
from [issue #31](https://github.com/kendarorg/jllm/issues/31) and from an external readiness review *(review)*:
- [ ] H6.1 Owner: full `mvn test` with coverage, first CI run, branch protection and required checks on `main`, signed
  commits; check whether `PermissionRulesPathTest.symlinkIntoDeniedDirIsResolved` also fails on `main` (WSL `/mnt/c`).
- [ ] H6.2 TLS tests against a real remote Docker host: expiry and rotation, daemon restart, network interruption,
  concurrent create and cleanup, IPv4 and IPv6 bind, `allowedClients` drop, rootless Docker, escape attempts.
- [x] H6.3 CI job for the Docker integration tests (needs a Docker service; `workflow_dispatch` if the runner cannot).
- [x] H6.4 Generated certificates rotate in place (`/rotate-cert`, also while busy and from the idle sweep at 24 h);
  recreate is the fallback. Operator certificates (`tlsCert`/`tlsKey`) are covered: the daemon reports `certNotAfter` on
  `/health`, `/rotate-cert` reloads the files, jllm warns once at 14 days and asks for a reload within 24 h (never recreates).
- [ ] H6.5 **Decided: deferred.** Mutual TLS. Revisit when daemons are reachable from outside a private network, or a
  leaked token must not be enough; client certificate rotation then joins H6.4.
- [ ] H6.6 Least privilege for the Docker API credentials (they control every sandbox host and all users' containers).
- [~] H6.7 Stronger isolation (partial: `sandbox.docker.runtime`, `sandbox.docker.seccompProfile` and
  `sandbox.docker.apparmorProfile` options done, see [apparmor_test](apparmor_test.md); gVisor / Kata / Sysbox /
  userns-remap runtime selection beyond `sandbox.docker.runtime` still open): gVisor / Kata / Sysbox / userns-remap
  runtime option.
- [ ] H6.8 Kubernetes backend for the sandbox.
- [x] H6.9 Shared sandbox registry and lifecycle for several web nodes: `SandboxLeaseStore` (SQL table `sandbox_leases`, in memory by default); any node serves any container, the lease and the shared last use decide who reaps. Exec tunnels stay per node.
- [ ] H6.10 Durable audit store (immutable records, actor, tool calls, approvals, admin changes, retention) and SIEM
  export; today only hooks and events.
- [ ] H6.11 Per-user quotas, token budgets and model spend limits (with P5.4 and [litellm](litellm.md)).
- [ ] H6.12 Supply chain: container image scan, SBOM, signed images and artifacts, provenance, license check; OWASP
  scan in CI is the only part done.
- [ ] H6.13 Backup of settings, users, roles and workspaces with a tested restore (with P5.2), encryption and retention.
- [~] H6.14 Independent penetration test, threat model, multi-instance failure test, disaster recovery exercise,
  incident response procedure, written security acceptance criteria. Partial: threat model, acceptance criteria and IR
  outline written (`docs/enterprise/threat-model-and-acceptance.md`); pen test, DR exercise and multi-instance failure
  test still open.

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

- 2026-12-02: hardening 6 follow-ups (plan `harden6`): in-place rotation of generated certificates (`/rotate-cert`, also while busy and from the idle sweep), reload of operator certificates from disk with an expiry warning at 14 days, daemon `/health` reports `certNotAfter`; shared sandbox registry (`SandboxLeaseStore`, SQL table `sandbox_leases`, any node serves any container, 10 s retry on contention); `sandbox.docker.runtime` option (gVisor, Kata); `HarnessConfig.Docker` builder as the one construction point; CI workflows (`docker-it`, `supply-chain`: SBOM, Trivy, license report); threat model, acceptance criteria and incident response (`docs/enterprise/threat-model-and-acceptance.md`); docs say sticky routing is needed only while a run is in flight. Not run: full build and coverage, the MySQL and PostgreSQL lease queries, the workflows, a real remote Docker host. Left: H6.1, H6.2, H6.5, H6.6, H6.8, H6.10-H6.14 and the seccomp/AppArmor part of H6.7.
- 2026-12-01: hardening 6 steps 1-7 (plan `harden6`): plain-TCP Docker API and open `allowedClients` refused by default, certificate lifetime `max(retention, 90)` days with rotation before a command, daemon connection cap, idle timeout and body limits, TLS tests, stale TLS docs fixed, CI workflow, sandbox image script. Left: phase 5b.

- 2026-12-01: sandbox hardening finished (plan `sandbox_hard`, removed; docs `docs/guides/sandbox.md`): `Layout` split
  from the runners, `LocalSandboxExecutor` and the daemon runner `RemoteExecSandboxExecutor` (standard and hardened
  profiles, scope `chat` | `user`), `SandboxFactory`, per-role sandbox kind, limits and clean-up policy, allowed images
  (digest-pinned default), docker host allowlist with per-user override, `BigFilesStorage` and SQL backup records
  (zip plus `docker commit` image, retention), `UserLifecycle` with optional user expiry and its sweep, per-user allowed
  scopes and picker, tarball download permission, scope-change migration, `run_js` jail root check, cross-platform mount
  paths, `AUDIT` hook events and sandbox metrics (Micrometer adapter), orphan sweep over every allowlisted host.
  Decisions: shell writes over a workspace quota are not blocked (documented); the CLI raises no sandbox events
  (documented). Left: LiteLLM key delete and session revoke steps (phases 2 and 3).

- 2026-11-30: LLM provider authentication (per-user key or OAuth login per provider, shared OAuth login or service token,
  `fast` provider, caller scope, fallback chain, admin and user UI, per-user metrics). Docs:
  `docs/guides/provider-auth.md`. Plans removed. Open: restrict the shared login to chosen users or roles.
- 2026-11-30: agent loop hardening: frozen verification config with drift report, opt-in structured completion
  result, cancel is not failure, shell-change undo (opt-in), plan-first mode (opt-in); tracing (`jllm-trace`,
  `jllm-otel`, `jllm-micrometer` plugins and their Spring starters); workflows: resume pins the recorded settings and
  the `checklist` task-loop step.
- 2026-11-29: security fixes (folder trust, `ConfigProvider` virtual web config, `shared-local` sandbox, env stripping,
  unattended runs, auth hardening, OWASP profile, `SECURITY.md`). Plan removed.
- 2026-11-27: decisions D1-D12 answered and written into the steps and plans.
- 2026-11-27: DNS pinning for the SSRF guard; role settings map and versioned SQL schema migration; writable settings
  sink (`SettingsSink`); IdP group-to-role mapping (docs `docs/enterprise/idp-role-mapping.md`). Their plans are removed.
