# Hardening 6 (issue #31, branch 28-docker-hardening)

NO RETROCOMPATIBILITY

## Goal

Close the Docker TLS gaps that block merging `28-docker-hardening`; document the rest. Scope is the remote sandbox
daemon (`core/jllm-harness-sandbox-docker`) plus CI and docs. Roadmap items (runtimes, Kubernetes, HA) stay out.

## Findings checked against the code

| Issue item | Verified | Where |
|---|---|---|
| Plain-TCP `DOCKER_HOST` only warns | yes: `warn.accept(...)` and the pin is read through that channel | `ContainerRegistry.create` (~l.268), `isPlainTcp` (~l.411) |
| Self-signed cert 30 days | yes, `-days 30` | `sandbox-agent.py` l.1061, `docs/guides/sandbox.md:459` |
| Expiry handling | partial: `connect` returns null when the cert is valid for less than 10 minutes, then the container is recreated at the next attach (workspace volume survives, background processes are lost). Not handled while a container stays attached and the cert lapses mid-use (`PinnedTrustManager` throws, no recreate on that path) | `ContainerRegistry` l.186-190, l.233; `PinnedTrustManager` l.41 |
| 256 MB body, no connection cap | yes `MAX_BODY = 256 MiB`; `ThreadingHTTPServer`, one thread per connection, no cap | `sandbox-agent.py` l.64, l.45 |
| openssl needs custom image | yes | `docker/sandbox/Dockerfile` |
| Docker API credentials give control of all containers | design property | docs only |
| gVisor/Kata/seccomp, Kubernetes, shared registry | not implemented | roadmap |
| Stale docs | `roadmap-and-limits.md:13` says TLS not implemented | docs |
| No CI | no `.github/` | repo |

## Steps

### 1. Refuse plain-TCP Docker API (P0)
- In `create`, when `tls == PINNED && isPlainTcp(ep)`: throw `SandboxUnavailableException` instead of warning, unless
  `sandbox.docker.allowInsecure=true` (then keep the warning).
- Unix socket, `ssh://` and `tcp://` with `DOCKER_TLS_VERIFY=1` stay allowed.
- Fail closed on `allowedClients`: in remote mode with a non-private `bindAddress` (or all interfaces) and an empty
  `allowedClients`, refuse to create the container unless the operator opts out explicitly (replaces the warning at
  `ContainerRegistry.create` ~l.263). Test both outcomes.
- Update the `allowInsecure` javadoc in `HarnessConfig` and the setting table in `roadmap-and-limits.md`.
- Test: plain `tcp://` endpoint refused by default, accepted with `allowInsecure`, TLS-verified endpoint accepted.

### 2. Certificate lifetime and rotation (P0)
- Handle expiry on the attached path: on a `CertificateException` for expiry from `DaemonClient`, drop the container
  and recreate it once, then retry the call; surface a clear error if the retry fails.
- Make validity configurable (`sandbox.docker.tlsValidityDays`, default 90; effective validity = `max(cleanup.retentionDays, tlsValidityDays)`, capped at 398 (also when retention is 0 = forever); passed as `JLLM_TLS_DAYS`; allowed 1-398)
  and have the sweeper recreate containers whose cert has less than the margin left, only when idle.
- Document that user-scope containers lose background processes at rotation, and that operator certs
  (`tlsCert`/`tlsKey`) are rotated by the operator.
- Tests: expiry before attach, expiry mid-session (fake clock or short-lived cert), idle sweep rotation.

### 3. Daemon DoS limits (P1)
- `sandbox-agent.py`: cap concurrent connections (semaphore, env `JLLM_MAX_CONNECTIONS`, default 64) and set a socket
  read timeout so idle handshakes release their slot.
- Lower `MAX_BODY` default to 16 MiB; keep file upload on a separate, explicitly larger limit (env
  `JLLM_MAX_UPLOAD`, default 256 MiB) only for the upload route; check `DaemonClient` upload sizes first.
- Tests in `test_sandbox_agent.py`: connection over the cap is refused, oversized body gets 413, slow client is dropped.

### 4. Reconcile docs (P0, small)
- `roadmap-and-limits.md:13`: replace the plaintext and "native TLS not implemented" statements with the current
  behavior (default pinned TLS, no mutual TLS, `allowedClients` is IP filtering and not authentication).
- State in `sandbox.md` and `security-model.md`: Docker API credentials give control of every sandbox host they reach
  and all users' containers there. Add the limits from steps 1-3.
- Add a short "not supported yet" list: alternative runtimes, custom seccomp/AppArmor, Kubernetes, shared registry
  (one JVM, sticky routing).

### 5. Ready sandbox image (P2)
- Publish or script the `docker/sandbox` build so remote mode is one step (a `scripts/` helper plus a doc line), or
  make the agent generate the cert with Python only when the `cryptography` module is present. Pick the first unless
  the second is cheap.

### 6. CI (P0 for merge)
- `.github/workflows/ci.yml`: JDK 21, `mvn -B verify` on push and PR; Python agent tests; OWASP
  dependency-check as a separate job using `owasp-suppressions.xml`.
- Docker integration tests (`DockerWslIntegrationTest` and the new TLS tests) in a second job with a Docker service,
  allowed to be manual (`workflow_dispatch`) if the runner cannot host them.
- Branch protection (required checks on `main`) is a repository setting: owner action, not code.

### 7. Extra TLS tests (P1)
- Wrong fingerprint, expired pinned cert, downgrade to plain http refused, `allowedClients` drop before handshake,
  IPv6 bind address. Extend `DaemonClientPinTest`.

## Status
Steps 1-7 implemented. Step 2 deviation: no new `tlsValidityDays` setting; validity is `max(cleanup.retentionDays, 90)`, cap 398
(env `JLLM_TLS_DAYS`); rotation happens in `ContainerRegistry.acquire` when the container is idle. Coverage run and eval: owner.

## Order and done criteria
1, 4, 6 first (small, unblock review), then 2, 3, 7, then 5.
Done when: `mvn verify` and the Python tests pass in CI, plain TCP is refused by default, expiry mid-session recovers,
and no doc states TLS is unimplemented.

## Decisions
- Mutual TLS: deferred. Token + pinned cert + `allowedClients` (enforced, step 1) are enough while the daemon is only
  reachable from a private network and jllm-web is the sole client. Revisit if daemons become reachable from outside a
  private network or defense in depth against a leaked token is required (client cert rotation would then join step 2).

- Cert lifetime: `max(cleanup.retentionDays, 90 days default)`, cap 398 (was fixed 30). Retention 0 (forever) gets the cap and still rotates. Longer lifetime means fewer rotations that drop background processes; the
  pin and the token, not the lifetime, are the security boundary. Update `-days` in `sandbox-agent.py` and the 30 days
  mention in `docs/guides/sandbox.md:459`.

## Open questions
None.
