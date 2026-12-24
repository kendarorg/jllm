# jllm-cluster-redis-spring-starter

With this starter on the class path and `jllm.cluster=redis`, several `jllm-web` nodes coordinate through Redis. Without
it, or with `jllm.cluster=memory` (the default), every coordination state stays in one process.

```
jllm-commons  <-  jllm-cluster (ports, memory)  <-  jllm-cluster-redis (Lettuce)  <-  jllm-cluster-redis-spring-starter
                        ^
                        jllm-web-commons, jllm-web-spring-starter (in-memory Cluster bean unless this starter provides one)
```

`jllm-cluster` (`libs/core/`) holds the five ports and their in-memory implementation: `ExpiringStore` (keys with a time to
live), `SharedCounters` (counters and token buckets), `LeaseLock` (named leases with an owner), `ClusterEvents` (event
streams with catch-up) and `ClusterSignals` (broadcast to every node), behind the `Cluster` facade. `jllm-cluster-redis`
(`libs/plugins/`) implements them on Redis; Lettuce is a dependency of that module only. One contract test suite
(`ClusterContractTest`) runs against both.

## Settings

| key | default | meaning |
|---|---|---|
| `jllm.cluster` | `memory` | `memory` or `redis`; anything else stops the start |
| `jllm.cluster.redis.url` | | `redis://host:6379/0`, `rediss://` for TLS; required with `redis` |
| `jllm.cluster.redis.password` | | when not in the URL (use a `${ENV}` placeholder) |
| `jllm.cluster.redis.prefix` | `jllm:` | prefix of every key and channel: several deployments can share one server |
| `jllm.cluster.redis.timeout-ms` | `2000` | a slower command counts as Redis being unavailable |
| `jllm.cluster.node-id` | host name | this node: stable across restarts (a restarted node keeps its sandbox leases) and unique in the cluster (a second live process with the same id is refused at start, or, when Redis was down at its start, stays not ready and takes no work) |

`jllm.cluster=redis` needs `jllm.store=sql` (the file store is the disk of one node): the start fails otherwise. It
also fails when `jllm.cluster=redis` is set and this starter is not on the class path. Redis 6.2 or later.

## What is shared

- OIDC and OAuth sign-in handshakes: the callback may reach any node.
- Sign-in locks (`SharedLoginThrottle`) and the administrator's unlock.
- Per-role rate limits (`SharedRateLimiter`, one Lua token bucket on the server's clock) and the usage and limit-hit
  counts of the admin views (`SharedUsageLedger`, kept 30 days from a user's first count).
- The test calls of a provider (5 per user and minute).
- Leadership of the user expiry sweep and of the scheduled backup: one node per period.
- Settings changes: a change stored on one node is signalled, and every other node reloads its settings (kill switch,
  disabled users, maintenance mode, providers). The poll of `jllm.maintenance.poll-seconds` stays as the fallback.
- Provider changes are serialized over the nodes and start from a fresh read of the store.
- The LiteLLM key sync of a user, one node at a time; the status of a restore and one restore at a time.
- Node liveness (`node:<id>`, 5 s): the sandbox takes over the containers of a dead node at once, and the docker host
  sweep runs on one node per host. The over-quota flag of a workspace, and the drop or stop of a user's containers,
  reach every node.
- Runs: the run lease (a chat runs on one node at a time), the event streams (any node streams a run, a reconnecting
  client catches up anywhere), cancel, steer and approvals routed to the node that runs it, and the failover of a run
  whose node died (see `docs/enterprise/deployment.md`).

Per node by design: the exec tunnel of a container without network (each node opens its own), `UserActivity` (last
seen), `execution.serializeRuns` and `maxParallel`; the `shared-local` sandbox keeps its files on one node.

Metrics: `jllm.cluster.errors` (calls that did not reach Redis) and `jllm.cluster.fail.open` with `jllm-micrometer`.
Multi-node test with nodes killed and services cut on purpose: `test/stack/cluster_nodes.py`.

The `jllm.retention.*` sweep runs on one node per day (leader lease).

## When Redis is down

The node starts and connects when Redis answers (at most one attempt a second). Readiness (`/api/health/ready`) is not
ready. Sign-in locks fail closed (every attempt refused for 30 s), rate limits fail open (counted in the cluster check
of the admin health detail and logged once a minute), sweeps and scheduled backups skip the cycle, a sign-in handshake
fails with a clear error, a settings change is stored but reaches the other nodes only by their poll, no run starts
(503), and a stream gets the events of the runs of its own node only.

## Packaging

The release ships the starter, `jllm-cluster-redis`, Lettuce, Netty and Reactor in `lib-ext/cluster`, on the loader path
of `run-web` and of the container image. Redis high availability (sentinel, cluster, managed service) is the operator's
choice.
