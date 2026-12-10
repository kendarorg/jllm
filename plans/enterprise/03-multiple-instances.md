# jllm-web on several instances

Today several nodes can share one SQL store, one lease table for sandbox containers and the atomic spend ledger (`SpendingManager`). Everything else that is live stays in the memory of one node. A run in flight is lost with its node, and sticky routing is recommended. This plan removes that limit in phases; phases 1 to 4 give usable multi-node without failover.

## Decisions

- SQL holds the durable data: users, chats, tokens, settings, spend ledger, `sandbox_leases`. Redis holds cluster coordination only: expiring keys, counters, locks, leases, streams, broadcast signals. Redis is not durable; everything in it can be rebuilt from SQL or is allowed to be lost.
- Redis only, no SQL coordination module: it gives sub-second propagation and a live event feed from any node. A takeover or propagation delay of about 5 s after a pod death is accepted (lease TTL about 5 s, renewed every 1 to 2 s). Normal-case propagation is sub-second.
- Not a `HarnessPlugin`. Cluster coordination is a port module plus one implementation module, in the store-module convention (`docs/guides/extending.md`, `core/jllm-sql`, `JllmSqlAutoConfiguration`, `@ConditionalOnMissingBean` defaults).
  - `jllm-cluster`: the ports, a thin facade and an in-memory implementation (today's behavior, the single-node default, no config change, no new dependency).
  - `jllm-cluster-redis`: the Redis implementation. Client Lettuce, only in this module, optional. A Spring starter under `frameworks/`.
  - Selected by a setting, `jllm.cluster=memory|redis` (default `memory`). `redis` requires `jllm.store=sql`; the file store cannot be multi-node, so startup fails with a clear message.
  - A second backend can be added later behind the same ports. Not planned.
- Docker holds the live workspaces in per-user container volumes. App nodes hold no workspace files; local disk is for tests and a single machine.
- Snapshot storage is a separate port, the workspace snapshot store (not part of cluster): save, restore, list, delete, retention. Encryption is inside the port, with a key the operator controls. It stores files only; the link between a snapshot and a conversation step lives in SQL.
- Snapshot implementations: local folder (tests), S3-compatible (AWS, MinIO, R2, Wasabi), restic (incremental, deduplicated, encrypted, many backends). Azure Blob and GCS later. Selected in settings like model providers and sandbox backends.
- App nodes are stateless: no sticky sessions needed. A node crash may cost at most the step that was running.
- Until phase 5, losing the in-flight runs of a crashed node is accepted.

## Ports (module `jllm-cluster`)

- `ExpiringStore`: put, get, take with TTL. Users: OIDC and OAuth handshakes.
- `SharedCounters`: add with TTL, token bucket. Users: login throttle, per-role rate limits. Redis side is a Lua token bucket.
- `LeaseLock`: acquire, renew, release, owner. Users: sweep leader, run ownership, container reaping.
- `ClusterEvents`: publish, subscribe, read from id with retention. Users: run event stream with catch-up. Redis Streams.
- `ClusterSignals`: small broadcast. Users: settings change, kill switches (`RunsSwitch`, `DisabledUsers`), cancel, steer and approval routing to the owner node.
- One contract test suite, run against the memory and the Redis implementation.

Outage behavior per port (Redis down or unreachable):

- Lockouts (`LoginThrottle`) and approvals: fail closed.
- Rate limits: fail open, with a metric and a log line.
- Sweeps and jobs: skip the cycle.
- Event feed: degrades to the owner node's local buffer.
- Handshakes: the login fails with a clear error; no state is guessed.
- Readiness (`/api/health/ready`) covers Redis when `jllm.cluster=redis`.

## What is per node today (verified in the code)

- Running chats: `AgentService.runs` (`ChatRun`, virtual threads, event buffer and subscribers), `RunExecutor.chats` (sub-agents).
- Pending approvals, dialogs and grants: `ApprovalService` maps; cancel and steer reach only the owner node.
- Login handshakes: `OidcApi.pending`, `OAuthApi.pending` and `OAuthApi.running`.
- Login throttle: `LoginThrottle.states` (lockouts). Rate limits: `InMemoryRateLimiter`, `RateLimits`; kill switches `RunsSwitch` and `DisabledUsers` between polls.
- Container registry: `ContainerRegistry` holds the started containers, their `ExecTunnel`s and DNS pins per node. Shared already: `SandboxLeaseStore` (`SqlSandboxLeaseStore`, table `sandbox_leases`, schema version 11; row: owner key, container, docker host, node, last use, lease end; `tryAcquire`, `renew`, `touch`, `release`), the lease taken or renewed on use (`ContainerRegistry.heartbeat`, 2 min), the idle sweep gated by the lease (`mayReap`), a create race settled by Docker's unique name with the loser attaching (`attachCreatedByOther`), and reattach from the Docker labels with token and certificate re-read (`attach`, `AgentCertificate.read`); tests in `SandboxLeaseRaceTest` (fake endpoint, one JVM). Not shared: the lease is not taken before create or start, the row has no config hash, the orphan sweep takes no lock.
- Sweeps and jobs: `UserExpirySweep`, `RetentionSweep`, `BackupScheduler` run on every node (the deletes are idempotent, the work is duplicated); the orphan sweep covers the main host and the allowlist hosts at start.
- Settings: `AbstractSettingsSink` keeps a snapshot; `SqlSettingsSink` sees other nodes' changes only after `reload()`; `onChange` is not wired across nodes. The maintenance flag already has `jllm.maintenance.poll-seconds`.
- Already shared in SQL: users, roles, sessions (`LoginSessionRepository` SQL implementation), chats, state, tokens, plugin storage, spend ledger, backup records (`SqlBackupRecordStore`).
- Already present, reused: per-user docker host override (admin allowlist), pinned TLS to the in-container agent, workspace backup (`WorkspaceBackups`, `BackupRecordStore`, `BigFilesStorage`), `UserLifecycle` user clean-up, health probes (`/api/health/ready`), Micrometer sandbox metrics.
- Docs that state the single-node limit are listed in phase 7.

## Phase 1: shared basics

- [ ] Module `jllm-cluster`: the five ports, the facade, the in-memory implementation, the contract test suite.
- [ ] Module `jllm-cluster-redis` (Lettuce) and its Spring starter under `frameworks/`; `jllm.cluster=memory|redis`; startup fails when `redis` is set with `jllm.store` other than `sql`.
- [ ] Login handshakes (`OidcApi`, `OAuthApi` pending state and running logins) on `ExpiringStore`; a callback may land on any node.
- [ ] `LoginThrottle` lockouts and counters on `SharedCounters` (fail closed); `InMemoryRateLimiter` and `RateLimits` on the token bucket (fail open with metric).
- [ ] One `LeaseLock` so a single node runs `UserExpirySweep`, `RetentionSweep` and the scheduled backup per period; the lock expires when its holder dies.
- [ ] Settings changes reach every node through `ClusterSignals` plus a settings version check (including the version check for provider writes); `RunsSwitch` and `DisabledUsers` through the same signals.
- [ ] Outage behavior as written above, with a test per port.

Done when two nodes behind a load balancer pass login, lockout, rate-limit, settings and sweep tests, and a node on `memory` behaves as today.

## Phase 2: containers reachable from any node

- [ ] Keep `sandbox_leases` in SQL as the record (owner key, container, docker host, node, last use, lease end); no second registry. Redis only caches lookups and holds the create lock if the Docker name race proves too slow.
- [ ] Placement rule for a user without an override: least loaded host of the allowlist; the chosen host is stored with the lease and does not move a running container.
- [ ] Share what is per node today: exec tunnel of a container without network and DNS pins, or document and test why they stay per node.
- [ ] Reap a container whose lease holder died, without waiting for a node to use it again (limit stated in `docs/guides/sandbox.md`), after the holder's liveness lease expired.
- [ ] Orphan sweep covers every allowlist host and runs under the leader `LeaseLock`, one leader lease per Docker host; no node stops another node's containers while its lease is live.
- [ ] Take the lease before create, start and stop (today only renewed on use and checked before reaping); add the config hash to the `sandbox_leases` row (schema step) so a node recreates only when the hash differs.
- [ ] Reattach after a node restart from the row and the labels only (no in-memory state): test that token and certificate are re-read and the container reused.
- [ ] Docs: sticky sessions not required for containers (`docs/guides/sandbox.md` lease section).
- [ ] Kubernetes backend (`plans/local/06-kubernetes-sandbox-backend.md`) uses the same `SandboxLeaseStore` and leader `LeaseLock`; its Pods carry the same owner and scope labels.
- [ ] Acceptance test: two harness instances on one real Docker host (Testcontainers, skipped without Docker): no double create, no foreign sweep, takeover after lease expiry.
- [ ] TLS between app nodes and the in-container agent exists (pinned certificate and token); add the multi-node tests (certificate rotation seen by all nodes). Mutual TLS stays deferred (`plans/local/05-docker-remote-host-and-isolation.md`).

Done when any node reaches any user's container with no duplicates and no node stopping another node's containers.

## Phase 3: workspace snapshot store

Separate port and modules; not part of `jllm-cluster`.

- [ ] Define the port (save, restore, list, delete, retention, encryption inside, operator-controlled key); no shim over `WorkspaceBackups`: replace its tarball path and `BigFilesStorage` use, change the callers.
- [ ] Implementations: local folder, S3-compatible (tested against MinIO), restic.
- [ ] Selection in settings like model providers and sandbox backends; admin UI entry.
- [ ] Label every tool read-only or editing; the shell counts as possibly changing.
- [ ] Per-step snapshots: after each file-changing step and at run end, incremental, only between tool calls, never while a command runs.
- [ ] Record the snapshot per conversation step in SQL (new schema step in `Schema.STEPS`); snapshot size and time recorded.
- [ ] Relation to existing backup records (`BackupRecordStore`, `docker commit` image): decide which stay (the `cleanup.action` backup-remove tarball) and which the snapshot store replaces.

Done when killing a container and restoring gives the workspace at the last step.

## Phase 4: runs visible from any node

- [ ] Run owner node in a `LeaseLock` in Redis, renewed while alive.
- [ ] Run events in Redis Streams (`ClusterEvents`): any node serves the live feed; a reconnecting client catches up from its last event id (replaces the in-process event buffer of `AgentService.ChatRun`).
- [ ] Approvals (`ApprovalService`), cancel and steer routed to the owner node through `ClusterSignals`.
- [ ] Remove the sticky-routing recommendation once these pass.

Done when a chat started on node A can be watched from B and approved on C.

## Phase 5: failover (rests on phase 3)

- [ ] Detect a dead owner by an expired run lease (about 5 s); one node wins the takeover.
- [ ] Load the conversation to the last finished step; restore the matching snapshot into a new container.
- [ ] Continue the run. Interrupted step: file edits are redone; shell commands and external calls are either asked of the user or marked failed and the model decides. Only effects outside the container need care.
- [ ] Spend of the interrupted turn: the provisional amount stays counted (accepted residue, see the spend ledger section of `docs/guides/extending.md`).
- [ ] Failover audit event and metric.

Done when killing a node mid-run lets the run finish on another node losing at most one step.

## Phase 6: lifecycle (alongside)

- [ ] User deletion also removes snapshots and their SQL links and the user's Redis keys (extend the `UserLifecycle` steps; containers, volumes, tarballs, backup records and spend are already removed).
- [ ] Loss of a Docker host: restore its users from the latest snapshots onto other hosts (needs phases 2 and 3).
- [ ] Snapshot retention as a single-node job under the leader lock (phase 1).

Done when a deleted user leaves nothing in SQL, Redis, Docker or the snapshot store, and a lost host is recovered by a test.

## Phase 7: operations (alongside)

- [ ] Readiness covers Redis, SQL and the snapshot store (extend the existing checks of `/api/health/ready`).
- [ ] Metrics: runs per node, containers per host, snapshot size and lag, failovers, Redis errors and fail-open count (extend the Micrometer plugin).
- [ ] Two-node test setup: Redis, PostgreSQL, MinIO, a Docker host; a test that kills nodes on purpose (relates to the multi-instance failure test in `plans/local/20-open-test-entry.md`).
- [ ] Docs updated and the single-node limit removed: `docs/enterprise/deployment.md` (State and scaling, compose note), `docs/enterprise/roadmap-and-limits.md` (Deployment, Stores, Docker sandbox rows), `docs/enterprise/securing-and-enterprise-setup.md` (sticky routing, workspace files outside SQL, checklist line), `docs/enterprise/hardened-config.md` (what this does not give you), `docs/enterprise/open-test-recipes.md` (per-node sweep, counters), `docs/enterprise/role-limits.md` (per-node counters), `docs/guides/sandbox.md` (lease limits), `docs/guides/extending.md` (cluster module), `docs/enterprise/pilot-admin-guide.md`, `docs/enterprise/litellm-smoke.md` and `plans/local/18-pilot-release-evidence.md` (single node as accepted limit). Document that Redis HA (sentinel, cluster, managed) is the operator's choice.

Done when the two-node test, including the kill tests, runs and the docs no longer name one node as the limit.

## Build order

1. Ports, in-memory implementation, contract tests.
2. Redis implementation passing the same contract tests.
3. Move callers: `OidcApi`, `OAuthApi`, `LoginThrottle`, `RateLimiter`, sweeps, `ApprovalService` and `AgentService`.
4. Phase 4 (runs visible from any node).
5. Phase 2 reaping (dead-holder containers, orphan sweep under the leader lock).
6. Phase 3 (snapshot store).
7. Phase 5 (failover).

Phases 6 and 7 alongside. Phases 1 to 4 give usable multi-node without failover.

## Testing

- [ ] Contract tests shared by memory and Redis implementations.
- [ ] Testcontainers for Redis and PostgreSQL; skipped cleanly without Docker; build and pass on Windows, Linux and macOS.
- [ ] Clock skew: lease and TTL decisions use the Redis server time and TTL, never node clocks; a test with skewed node clocks.
- [ ] Kill-node tests: lease expiry, takeover, event catch-up, sweep leader change.
- [ ] Redis outage tests per port (fail closed, fail open, skip, degrade).

## Not in scope / accepted

- Redis is not durable. A Redis restart loses leases, handshakes and counters only; runs in flight may fail over (phase 5) or be lost before it lands.
- Takeover and propagation delay of about 5 s on pod death.
- Loss of in-flight runs on a node crash until phase 5.
- No external security audit.
- Redis HA (sentinel, cluster, managed service) is the operator's choice and is documented, not provided.
- A second cluster backend behind the same ports is possible later; not planned.
- Kubernetes backend (`plans/local/06-kubernetes-sandbox-backend.md`) and mutual TLS are separate.
- No per-user docker host selection plan, no TLS-to-agent plan and no workspace-backup-store plan exist as separate items; the first two are implemented, the third is `plans/local/03-backup-restore-leftovers.md` (archive backup only).
