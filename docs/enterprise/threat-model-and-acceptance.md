# Threat model and acceptance criteria

Threat model of the Docker sandbox, the checks to pass before sensitive workloads, and an incident response outline.
It restates what [Security model](security-model.md), [Roadmap and limits](roadmap-and-limits.md) and the
[Sandbox guide](../guides/sandbox.md#security) say; it adds no new control. There has been no external security audit
and no penetration test. Items marked **not implemented** or **open** are not done.

## 1. Scope and assets

In scope: the Docker sandbox (`jllm-harness-sandbox-docker`), the in-container daemon, and the web node that drives it.

| Asset | Where it lives | Why it matters |
|---|---|---|
| Host running containers | Docker host(s), main or per-user | code in a container that escapes reaches the host |
| Docker API credentials | `DOCKER_HOST`, TLS client certificates, ssh keys on the web node | control every sandbox host they reach and all users' containers |
| User workspaces | container volume or work dir, backups | user files and source code; the quota is not enforced by the volume |
| Tokens | per-container `X-Jllm-Token` (tmpfs, 0600); OAuth tokens (`TokenStore`, `JLLM_TOKEN_KEY`) | token plus pinned certificate authenticate the daemon |
| Model keys | settings (`${ENV}`), per-user keys, shared OAuth login | spend and data access at the provider |
| Daemon TLS key | in container tmpfs, never leaves it | impersonation of the daemon |

Out of scope: prompt injection itself (not solved, see [Security model](security-model.md#6-what-it-does-not-cover)),
model provider data handling, the IdP.

## 2. Threat model

### Actors and trust boundaries

| Actor | Trust |
|---|---|
| User | authenticated, may be hostile to other users |
| Model / injected text | untrusted caller of tools |
| Other tenant | another user or chat on the same Docker host |
| Network attacker | can reach the daemon port or the path to the Docker host |
| Compromised web node | holds Docker API credentials, token store key and model keys |

```mermaid
flowchart LR
  M[Model / user input] -->|tool calls| W[Web node]
  W -->|Docker API: TLS or ssh| D[Docker host]
  W -->|HTTPS, pinned cert + token| C[Daemon in container]
  D --- C
  N[Network attacker] -. port .-> C
```

Boundaries: model to web node (tool pipeline); web node to Docker API; web node to daemon; container to host.

### Threats, controls, residual risk

| Threat (STRIDE) | Control | Residual risk |
|---|---|---|
| Network attacker reads or alters Docker API traffic (T, I) | a plain `tcp://` `DOCKER_HOST` is refused unless `allowInsecure=true`; use `DOCKER_TLS_VERIFY=1` or `ssh://` | `allowInsecure=true` removes the protection; the pin is worthless over plain tcp |
| Network attacker impersonates the daemon (S) | certificate pinned by SHA-256 fingerprint, read through `docker exec`; or operator certificate with `trustStore` and host name check; token in `X-Jllm-Token` | trust root is the Docker API channel; host name not checked for the self-signed pin |
| Network attacker calls the daemon (S, E) | per-container token (constant-time compare), `allowedClients` CIDRs checked before the handshake, private `bindAddress` plus firewall | **no mutual TLS** (below); behind the Docker userland proxy or Docker Desktop the daemon sees the bridge gateway, so `allowedClients` is defence in depth only |
| Network attacker exhausts the daemon (D) | `JLLM_MAX_CONNECTIONS` 64, `JLLM_IDLE_TIMEOUT` 60 s, `JLLM_MAX_BODY` 16 MiB, `JLLM_MAX_UPLOAD` 256 MiB | limits are per daemon; no per-address rate limit |
| Stale or leaked certificate (S, I) | validity max(backup `retentionDays`, 90 days), capped at 398 days; replaced on reattach and when under 10 minutes remain; key and token in tmpfs, not in env, `docker inspect` or backups | a copied key stays valid until expiry or container replacement |
| Model or injected text runs commands (E) | tool kinds, approval, `deny` rules, hooks, role sandbox, `hardened` profile (no network by default) | injection not solved; `docker-open` has network and `curl` is only checked by a text filter (when a block list is set), so egress must be firewalled |
| Code in a container reads other tenants (I, E) | one container per chat or user, per-container network, `JLLM_*` stripped from commands, rootless Docker as deployment requirement | shared kernel. gVisor / Kata are selectable with `sandbox.docker.runtime` but not tested here. Custom seccomp (`sandbox.docker.seccompProfile`) and AppArmor (`sandbox.docker.apparmorProfile`) profiles are implemented and CI-tested (`.github/workflows/sandbox-isolation.yml`, manual run), not on by default |
| Script code runs on the web node (E) | optional `container` `run_js` strategy (plugin `jllm-dockerjs`, per role): the script runs in the sandbox container, the node runs no script code; in-process stays the default | the node-side isolate/engine is still used by every role that does not select `container` |
| Runner in the container forges or replays tool calls (S, T, E) | the runner is untrusted and only proposes calls; the server checks run id and per-run token (constant time), state, call number, allow list (no shell, sub-agents, nested scripts), call budget, wall clock, and applies the normal gating and taint to every call; redelivered calls are served from cache and never run twice; forged calls are killed and audited as a distinct event | a forged call can do only what the real script could; the runner's value and console are attacker-controlled and are capped, sanitized and tainted like any tool output |
| `container` strategy unavailable or skewed image (D, E) | fail closed: no container, daemon or plugin, or a protocol version mismatch, makes `run_js` return an error, never an in-process run; server-owned clocks, process-group kill, container restart, and a runner dead-man's switch when the server is silent | the image is pinned independently of the server; pin it by digest, scan it in CI and verify the deployed digest |
| Container escape (E) | the container profile, rootless Docker | kernel or runtime flaw defeats it; no extra runtime layer |
| Compromised web node (E, I) | token store encrypted with `JLLM_TOKEN_KEY`; admin-only settings; audit hooks | its Docker API credentials control every sandbox host and all users' containers there; so does anyone who steals them |
| User denies an action, or admin change unseen (R) | `AUDIT` hook events for admin changes and sandbox lifecycle | audit only helps if a sink is configured; no tamper-proof storage in jllm |
| Run lost when a node fails (D) | with the SQL store and `jllm.cluster=redis` every node serves every chat; containers are shared through the lease table | with `jllm.cluster=redis` another node takes the run over within about 7 seconds and continues it from the last finished step; the interrupted calls are reported to the model, not run again, and the workspace is put back to the last step snapshot when there is one (see [Deployment](deployment.md)); exec tunnels are per node. Tested with nodes in one JVM (`ClusterRunsTest`, also on Redis) and with three node processes, killed or cut from Redis on purpose (`test/stack/cluster_nodes.py`). A node cut from Redis but alive keeps its run until it reaches Redis again; Redis itself is a single point unless the operator makes it highly available |

### Decision: no mutual TLS

Authentication of the client is token plus pinned certificate plus `allowedClients` IP filtering. Mutual TLS is
deferred. Revisit when: the daemon port must cross an untrusted network; a token leak is judged likely (for example
shared logs of the web node); a customer or policy requires client certificates; or the Docker userland proxy no longer
hides client addresses from `allowedClients`.

## 3. Acceptance criteria before sensitive workloads

Tick each item with evidence (link, date, owner). Unticked means not allowed to host sensitive data.

| # | Criterion | Status in this repository |
|---|---|---|
| 1 | CI green, including the Docker integration tests | confirm on the release commit |
| 2 | OWASP dependency check: no finding with CVSS 7 or higher | dependency scan in CI exists ([SECURITY](../../SECURITY.md)); confirm result |
| 3 | Sandbox image scanned, pinned by digest, has `openssl` and the Python `ssl` module | operator task |
| 4 | TLS tests pass: remote host served over TLS, plain `tcp://` refused, `allowInsecure` off, own certificate path | run `DaemonClientPinTest`, `RemoteExecSandboxExecutorTest` and the daemon tests in `libs/core/jllm-harness-sandbox-docker/src/test/python`; against a real remote Docker host these are not yet run (H6.2) |
| 5 | `allowInsecure=false` everywhere; no WARN about plain http in the log | operator check |
| 6 | `allowedClients` set to CIDRs (not `0.0.0.0/0`), private `bindAddress`, firewall or security group on the port | operator check |
| 7 | Docker API over TLS (`DOCKER_TLS_VERIFY=1`) or `ssh://`; credentials stored and rotated as secrets | operator check |
| 8 | Rootless Docker; `hardened` profile and `none` network for untrusted roles | operator check |
| 9 | `JLLM_TOKEN_KEY` set and backed up; web node not started with clear-text tokens | operator check |
| 10 | `AUDIT` hook sink configured and tested; log retention agreed | operator check |
| 11 | Backup and restore of settings and workspaces tested | built in ([Backup and restore](backup-and-restore.md)); automated restore tests on the file, SQLite, PostgreSQL and MySQL stores; **open until the manual restore exercise of that page is done on the pilot store and recorded** |
| 12 | Disaster recovery exercise done | scripted: `test/stack/dr_drill.py` (the whole site lost, rebuilt from the database dump and from the jllm archive, recovery time per path); runbook and manual part in [Disaster recovery](disaster-recovery.md); **open until the drill report of the release build passes and the manual part is recorded** |
| 13 | Multi-instance failure test done (node loss with in-flight runs) | scripted: `test/stack/cluster_nodes.py` (three nodes on Redis, PostgreSQL, MinIO and a Docker host; a node killed mid-run and while it holds a container; Redis stopped; PostgreSQL and the snapshot store cut; a node cut from Redis with a run in flight), run with `--report` on every release tag by `.github/workflows/cluster-drills.yml` ([Multi-node test](open-test-recipes.md#multi-node-test)); **open until the report of the release build passes and is attached to the pilot file** |
| 14 | External penetration test done, findings fixed or accepted in writing | **open** |
| 15 | Incident response outline (section 4) adopted with named owners and contacts | operator task |
| 16 | Hardened configuration applied ([Hardened configuration](hardened-config.md)) | operator check |

## 4. Incident response outline

Outline only: not a tested procedure. No incident drill has been run. Loss of the whole site is covered by
[Disaster recovery](disaster-recovery.md).

### Common first steps

1. Declare the incident, record time and owner. Stop new runs on the affected web node or host if possible.
2. Preserve evidence before deleting: export `AUDIT` hook events and web node logs; `docker inspect` and `docker logs`
   of affected containers; keep the volumes.
3. Find containers: `docker ps -a --filter label=jllm=1` (labels `jllm.kind`, `jllm.owner` identify type and user).

### Token or certificate suspected leaked

| Step | Action |
|---|---|
| 1 | Replace the container: remove it (`docker rm -f`); the next use creates a new key, certificate and token. User volumes stay |
| 2 | If an operator certificate leaked, issue a new one and update `tlsCert` / `tlsKey` |
| 3 | Check `allowedClients`, `bindAddress` and firewall: was the port reachable from outside? |
| 4 | Review `AUDIT` events and daemon access for the exposure window |

### Container escape suspected

1. Isolate the Docker host (network); treat the host and all its containers as compromised.
2. Take evidence (step 2 above), then follow the Docker host compromised steps.
3. Note the image, profile, role and `docker-open` or network settings used; report the cause (section below).

### Docker host compromised

| Step | Action |
|---|---|
| 1 | Cut the host from the web node; remove it from the per-user host list |
| 2 | Rotate the Docker API credentials (TLS client certificates, ssh keys) for every host they reached |
| 3 | Remove containers labelled `jllm=1` on the host; rebuild the host from a clean image |
| 4 | Rotate secrets that were reachable: model keys, OAuth tokens, `JLLM_TOKEN_KEY` (stored tokens become unreadable: users log in again), user sessions |
| 5 | Restore workspaces from backup after checking them; tell affected users |

### Who to notify

| Who | When |
|---|---|
| Your own security contact and data protection owner | any suspected leak of user data, per your own policy and legal duties |
| Affected users | workspaces or tokens exposed |
| jllm maintainers: private email **github@kendar.org** per [SECURITY](../../SECURITY.md); no public issue or pull request | the cause looks like a flaw in jllm |
| Model providers | model keys exposed |

SECURITY.md states only the private reporting address; it defines no response times or escalation levels.
