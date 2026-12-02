# Seccomp and AppArmor sandbox tests (H6.7 follow-up)

## Goal

Close the open half of H6.7 (`plans/TODO.md`): add custom seccomp and AppArmor profile options to the Docker sandbox
(`core/jllm-harness-sandbox-docker`) and CI jobs that prove each profile is actually enforced against a running
sandbox container, not just passed through. **Seccomp comes first and is the primary target**: it needs no extra CI
infrastructure (works on any runner, including GitHub-hosted and GitLab shared runners, with no host-side profile
loading). AppArmor is a secondary, follow-on step, since it only works where the host kernel has AppArmor as its LSM.
gVisor/Kata/Sysbox/userns-remap and the rest of H6.7 stay out of this plan. Both CI jobs are manual-only (`workflow_dispatch`), in a separate workflow from the existing automatic `docker-it`/`ci` pipelines — they never run on every push or PR.

## Findings checked against the code

| Item | Status | Where |
|---|---|---|
| `sandbox.docker.runtime` (OCI runtime select) | implemented, same pattern a seccomp/AppArmor option should follow | `ContainerRegistry.java` ~l.937 |
| Custom seccomp / AppArmor profile | **not implemented** | `docs/enterprise/threat-model-and-acceptance.md:57`, `plans/TODO.md` H6.7 |
| Docker integration CI job (`docker-it`) | exists, GitHub Actions, uses a Docker service | `plans/TODO.md` H6.3 (done) |
| Seccomp | a syscall filter attached per-container by Docker/runc at `docker run` time via `--security-opt seccomp=<file>`; no host-side loading or kernel profile cache, just `CONFIG_SECCOMP` in the kernel (universal on modern Linux); works identically on bare hosts, GitHub-hosted runners, and nested `docker:dind` on shared GitLab runners | n/a (runner environment fact) |
| AppArmor | an LSM; the profile must be parsed and loaded into the host kernel's profile cache (`apparmor_parser -r -W`) before use, which needs a real, non-nested view of the host kernel; GitHub-hosted `ubuntu-latest` runners have AppArmor enabled on the host by default so this works there without a self-hosted runner, but it would need one on GitLab shared runners (nested `docker:dind` does not reliably expose `/sys/kernel/security/apparmor`) | n/a (runner environment fact) |
| Docker's own `docker-default` AppArmor profile | applied automatically to every container whenever the host has AppArmor enabled (true on `ubuntu-latest`), independent of any `--security-opt` the caller passes; it unconditionally denies `mount`, regardless of capabilities. A CI step meant to show "no confinement" must pass `--security-opt apparmor=unconfined` explicitly — omitting `--security-opt` is not actually unconfined. Found when `sandbox-isolation.yml`'s baseline "mount works without the profile" step failed with "Permission denied" on a real run, before any custom profile was even applied | `.github/workflows/sandbox-isolation.yml` baseline steps |

## Steps

### 1. `sandbox.docker.seccompProfile` option (P0)
- Add the setting next to `sandbox.docker.runtime` in `HarnessConfig`/`ContainerRegistry`: a free-form filesystem
  path to a seccomp profile JSON file (not a fixed/baked-in choice) — the operator can point it at the shipped
  `docker/sandbox/seccomp/jllm-sandbox.json`, a copy of it they've customized, or an entirely different profile they
  wrote themselves. Default is empty/unset, which keeps Docker's built-in default seccomp profile (current behavior
  unchanged), since turning this on has an infra requirement the default can't assume: the file must actually exist
  and be readable wherever the container is created. A change recreates the container like `runtime` does.
- Pass it as `--security-opt seccomp=<path>` when creating the container.
- Document the setting in `docs/guides/sandbox.md`'s settings table, next to `sandbox.docker.runtime`, and include a
  short worked example there showing the setting pointed at the shipped `docker/sandbox/seccomp/jllm-sandbox.json`
  as a copyable starting point (see step 7).
- Unit test: invalid/missing profile path rejected, valid profile reaches the container create call, empty value
  keeps Docker's default seccomp behavior.

### 2. Ship a baseline seccomp profile (P0)
- Add `docker/sandbox/seccomp/jllm-sandbox.json`: start from Docker's `default.json` seccomp profile and subtract
  (deny `ptrace`, `mount`, `umount2`, `reboot`, `init_module`/`delete_module`, raw socket creation), don't write one
  from scratch.
- No host-side setup needed: the profile file just needs to be present where the sandbox daemon/agent can read it.

### 3. CI job proving seccomp enforcement (P0)
- A new, separate workflow file (e.g. `.github/workflows/sandbox-isolation.yml`), triggered only by `workflow_dispatch`
  (manual run from the Actions tab). Do not add it to `push`/`pull_request` triggers and do not fold it into the
  existing `ci`/`docker-it` workflows.
- Its own separate host-level job (e.g. `seccomp-enforcement`): steps run directly on the runner's host Docker
  daemon, not nested inside a Docker-in-Docker service, and not combined into the same job as the AppArmor test in
  step 6.
- Runs on any standard CI runner (GitHub Actions `ubuntu-latest`, or a GitLab shared runner if this project ever
  needs one there) with no self-hosted runner or VM provisioning, since seccomp has no host-loading step.
- Job step: run a container with `--security-opt seccomp=docker/sandbox/seccomp/jllm-sandbox.json` and assert a
  denied syscall fails (non-zero exit or killed process, depending on the profile's default action) while an
  allowed action still succeeds. Keep this independent of the full sandbox harness so it can run without a
  daemon/agent image.
- No cleanup step needed: nothing is loaded host-wide, so there is nothing to unload between runs.

### 4. `sandbox.docker.apparmorProfile` option (P1, follow-on)
- Add the setting next to `sandbox.docker.runtime` in `HarnessConfig`/`ContainerRegistry`: a free-form AppArmor
  profile name (not a fixed/baked-in choice) — the operator can point it at `jllm-sandbox` (the shipped profile,
  once loaded on the host) or at any other profile name they've loaded themselves. Name validated to letters,
  digits, `_`, `.`, `-` only. Default is empty/unset, which disables AppArmor confinement (current behavior
  unchanged), since turning this on has an infra requirement the default can't assume: the named profile must
  already be loaded into the host kernel's AppArmor profile cache via `apparmor_parser` before the container starts.
  A change recreates the container.
- Pass it as `--security-opt apparmor=<name>` when creating the container.
- Document next to the seccomp setting in `docs/guides/sandbox.md`, with a worked example showing
  `sandbox.docker.apparmorProfile=jllm-sandbox` paired with the `apparmor_parser -r -W` load step needed first (see
  step 7).
- Unit test: same shape as step 1's.

### 5. Ship a baseline AppArmor profile (P1, follow-on)
- Add `docker/sandbox/apparmor/jllm-sandbox.profile`: deny raw sockets, deny mount, deny ptrace of processes outside
  the profile, deny write to `/proc/sys`, allow the rest `docker-default` allows (start from `docker-default` and
  subtract, don't write one from scratch).
- Document in `docs/guides/sandbox.md` that this profile must be loaded on the Docker host
  (`apparmor_parser -r -W`) before `sandbox.docker.apparmorProfile` is set, same as any OCI runtime needing
  host-side setup.

### 6. CI job proving AppArmor enforcement (P1, follow-on)
- Same manual-only workflow as step 3 (`workflow_dispatch` only, in `.github/workflows/sandbox-isolation.yml`, not
  `push`/`pull_request`, not folded into `ci`/`docker-it`).
- Its own separate host-level job (e.g. `apparmor-enforcement`), independent of the `seccomp-enforcement` job from
  step 3: steps run directly on the runner's host (needed here specifically so `apparmor_parser` reaches the real
  host kernel's AppArmor profile cache, not a nested Docker-in-Docker view), and not combined into the same job as
  the seccomp test.
- Target GitHub Actions (this repo's existing CI): GitHub-hosted `ubuntu-latest` runners already have AppArmor
  enabled on the host, so no self-hosted runner or VM provisioning is needed here either. If this job ever needs to
  run on GitLab CI instead, it would need a self-hosted runner on an AppArmor-enabled host (e.g. an Oracle Cloud
  Always Free Ubuntu VM), locked/protected/tagged to this project, since GitLab's shared runners can't be relied on
  for this.
- Job step: `apparmor_parser -r -W docker/sandbox/apparmor/jllm-sandbox.profile`, then run a container with
  `--security-opt apparmor=jllm-sandbox` and assert the same deny/allow pattern as the
  seccomp job.
- `apparmor_parser -R` in an `if: always()` cleanup step so the runner host doesn't accumulate loaded profiles
  across job runs.

### 7. Docs, including sample profiles (P1, small)
- `docs/enterprise/threat-model-and-acceptance.md:57`: replace "custom seccomp and AppArmor profile: not
  implemented" with the current state once each lands (seccomp implemented and CI-tested; AppArmor implemented and
  CI-tested once step 6 lands).
- `plans/TODO.md` H6.7: split into two lines (seccomp, AppArmor), mark each done as it lands, keep
  gVisor/Kata/Sysbox/userns-remap open.
- `docs/guides/sandbox.md`: add a short "sample profiles" subsection alongside the settings table, pointing at the
  two shipped files (`docker/sandbox/seccomp/jllm-sandbox.json`, `docker/sandbox/apparmor/jllm-sandbox.profile`) as
  ready-to-use starting points, with the exact commands to copy/load them: setting
  `sandbox.docker.seccompProfile=docker/sandbox/seccomp/jllm-sandbox.json` directly for seccomp (no host step
  needed), and for AppArmor, running `apparmor_parser -r -W docker/sandbox/apparmor/jllm-sandbox.profile` on the
  Docker host once, then setting `sandbox.docker.apparmorProfile=jllm-sandbox`. Note both are deny-list baselines
  meant to be copied and extended, not used unmodified in production without review.

## Status

Not started.

## Order and done criteria

1, 2, 3 first (seccomp: no extra CI infrastructure needed, smallest path to a passing enforcement test), then 4, 5,
6 (AppArmor follow-on), then 7. Both CI jobs (3 and 6) ship as `workflow_dispatch`-only from day one; do not wire them into automatic push/PR triggers as a later step.
Done when: both `sandbox.docker.seccompProfile` and `sandbox.docker.apparmorProfile` validate and reach container
creation, both CI jobs fail if their profile isn't enforced (sanity-checked by temporarily breaking each profile and
seeing the job catch it), and no doc still says either is unimplemented.

## Decisions

- Seccomp before AppArmor: seccomp needs zero extra CI infrastructure (no host-side profile loading, works on any
  runner including constrained ones like GitLab shared runners), so it's the faster and more portable win. AppArmor
  is still worth doing because it covers a different layer (path/capability/mount confinement vs seccomp's syscall
  filtering), but it only works where the host exposes a real AppArmor-enabled kernel, so it stays second.
- GitHub Actions over GitLab CI for the AppArmor job: this repo's CI already lives in `.github/workflows`, and
  GitHub-hosted runners have AppArmor on the host already, so no self-hosted runner, VM provisioning, or
  network/runner isolation work (project/protected/locked runner, firewall rules, sudoers scoping) is needed. That
  provisioning path stays documented here only as the fallback if the job ever has to move to GitLab CI. The
  seccomp job has no such constraint either way.
- Profile scope: both baseline profiles are a deny list derived from Docker's defaults (`default.json` /
  `docker-default`), not written from scratch, to avoid breaking existing sandbox tool use while still closing the
  gaps the threat model calls out.
- Manual trigger only: both enforcement jobs run containers with intentionally relaxed/broken security options to prove the deny side of the test, and load/unload AppArmor profiles on the runner host; keeping them `workflow_dispatch`-only avoids running that on every push/PR and keeps them easy to re-run on demand when the profiles change.
- Separate host-level jobs, not combined: seccomp and AppArmor run as two independent jobs in the same workflow
  rather than steps in one job, and both run directly on the runner host rather than nested inside `docker-it`'s
  Docker-in-Docker service. This keeps a failure or a broken security option in one test from affecting the other,
  and avoids relying on `docker:dind` exposing the host's `/sys/kernel/security/apparmor` for the AppArmor job.
- Path/name, not a boolean toggle: both settings stay free-form (a path for seccomp, a name for AppArmor) rather
  than a simple on/off switch tied to the shipped profile, so an operator can bring their own profile instead of
  being limited to the one jllm ships. Both default to empty/unset (equivalent to "off") precisely because enabling
  either has an infra requirement — an existing, readable file for seccomp, or a profile already loaded on the host
  for AppArmor — that can't be assumed true by default. The two shipped profiles under `docker/sandbox/` are meant
  as documented, copyable sample values for that setting (see step 7), not a hidden hardcoded default.

## Open questions

None. Resolved: seccomp and AppArmor each run as their own separate host-level CI job (see Decisions).
