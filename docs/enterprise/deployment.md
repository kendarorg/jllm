# Deployment

Three shapes, from lightest to heaviest.

| Shape | What you run | When |
|---|---|---|
| **Embedded** | the `jllm-harness` jar inside your application | the agent is a feature of an existing service |
| **Web** | `jllm-web` (Spring Boot jar) | an internal chat for a team, behind your proxy |
| **Custom web** | `jllm-web-spring-starter` in your own Spring Boot app | your own sign-in, UI and stores |

[`jllm-cli`](../../jllm-cli/README.md) is the terminal front end, for developers' machines.

## Requirements

Java 21. A model: Anthropic or any OpenAI-compatible endpoint, including local ones (Ollama, vLLM, llama.cpp). Docker,
only for the Docker sandbox.

## Building the configuration

A real **Web** setup is built with the [guided setup](../getting-started/setup-wizard.md) (`jllm-setup`): store,
sign-in mode, model providers, image catalog, roles with their sandbox kind and limits, users, and the start command
or a zip with the SQL script and start scripts for SQLite, MySQL or PostgreSQL. The shipped configurations
(`unsafe`, `webSafe`, `cliSafe`) are for testing. The wizard writes one instance: the proxy, the bind address,
`JLLM_TOKEN_KEY` and the Redis cluster of [State and scaling](#state-and-scaling) are set as described on this page.

## Hardening checklist

- [ ] Put `jllm-web` behind a reverse proxy with TLS and set `jllm.web.public-url` to the external URL. Event streams
      need proxy buffering off and no response timeout; set `spring.mvc.async.request-timeout=-1`.
- [ ] Use OIDC or your own `WebAuthentication`; turn off the built-in password mode (`jllm.auth.mode=oidc`).
- [ ] With the built-in password mode, set `jllm.web.use-real-password=true` so no user keeps the default password; the admin password is in the startup log (WARN, once).
- [ ] The web app sends a `Content-Security-Policy` (same-origin only, no framing), `X-Content-Type-Options: nosniff` and `Referrer-Policy: no-referrer`. Tighten or replace the policy with `jllm.web.content-security-policy`; `off` removes the CSP header (do not do this when exposed). A reverse proxy must not strip these headers.
- [ ] Set `jllm.web.enforce-password-change-on-loopback=true` when anything on the host forwards remote traffic (reverse proxy, SSH or cloud tunnel, sidecar, port forward). The loopback exemption of the default-password enforcement is off when a forwarding header is present or `server.address` is unset, `0.0.0.0` or `::`; a proxy, tunnel or sidecar that adds no forwarding header makes remote requests look local, so the exemption must not be relied on there.
- [ ] Set `web.blockLocalHost=true` (settings file) so `web_fetch` and `web_download` cannot reach loopback, link-local or private addresses; add `web.blockExtraAddresses` for internal hosts.
- [ ] Give the roles that need files or `bash` a `docker-isolated` or `docker-open` sandbox (daemon mode); the default is `none`, and the web has no plain `local` kind (`shared-local` is bwrap-confined on Linux only). Run the JVM as an
      unprivileged user. MCP servers must be streamable HTTP: the web ignores stdio servers (warning in the log).
- [ ] Set `JLLM_TOKEN_KEY` (`openssl rand -base64 32`) so OAuth tokens are encrypted at rest. Without it the server
      refuses to start when `jllm.web.use-real-password=true` or `server.address` is not loopback (unset, `0.0.0.0`
      and `::` count as non-loopback), unless you set `jllm.web.allow-unencrypted-tokens=true`; on a local-only server
      it starts with a WARN. Pass secrets by `env:` or `${VAR}`.
- [ ] With docker sandboxes: set `JLLM_SNAPSHOT_KEY` (`openssl rand -base64 32`, kept apart from the backups: losing it
      loses the workspace snapshots) and choose the workspace snapshot store in Administration, Snapshots (`local`
      folder, S3-compatible or restic; on several instances one every instance reaches). See the
      [sandbox guide](../guides/sandbox.md#workspace-snapshot-store).
- [ ] Add `permissions.deny` rules for what must never run, and visibility lists on every MCP server and REST API.
- [ ] Mark read-only sources `readOnly` and give your own tools the honest `ToolKind`.
- [ ] Set `maxTurns`, `maxTokens` and `contextTokens`; set provider `pricing` to see cost and role `cost-budget` to limit it.
- [ ] Decide where chat history lives and who can read it (`.jllm/history` files in the library and CLI; the SQL database in the `jllm-web` release).
- [ ] Wire metrics ([Observability](observability.md)) and an audit hook ([Governance](governance-and-audit.md)).

## State and scaling

In the library and the CLI state is on local disk (chat history under `.jllm/history`). The `jllm-web` release keeps
users, roles, skills, sessions, tokens, settings and chats in a SQLite file by default (`jllm.store=file`: `webauth/`
files and sessions in memory, so a restart signs everyone out: one instance only). With the SQL store and
`jllm.cluster=redis` any number of instances serve the same users behind a plain load balancer, without sticky
sessions:

- Chat, sub-agent and state stores are ports (`ChatSessionStore`, `SubAgentRunLog`, `StateStore`).
- Users, roles, skills and login sessions have repository interfaces in `jllm-harness`. `jllm-sql-spring-starter`
  ([README](../../libs/frameworks/jllm-sql-spring-starter/README.md)) implements them, and the chat, state, settings, trust and token
  stores, in SQL: SQLite (default, bundled), MySQL or PostgreSQL,
  chosen by the scheme of `jllm.sql.url` alone; plain JDBC, no JPA/Hibernate/Spring Data. The release ships it in
  `lib-ext/sql` (SQL by default; `jllm.store=file` keeps the files). The MySQL (GPL) and PostgreSQL drivers are not
  bundled: `setup` / `fetch-sql-driver` download them with a pinned SHA-256. Set `JLLM_TOKEN_KEY` to encrypt stored tokens.
  The schema migrates itself: `schema_version` holds its version, and at start a server runs the missing steps in order under the schema lock; a database newer than the server is refused. Plugin storage (workflows included) is in SQL too (files under `.jllm/plugin-data` with `jllm.store=file`). The workspaces of the docker sandboxes live in their containers and in the workspace snapshot store ([Sandboxes](../guides/sandbox.md)), reachable from every node; only the `shared-local` sandbox keeps them in the chats directory of one node.
- A `TokenStore` that reports `crossProcess()` can be shared between instances.
- Any node can serve an idle chat: history and state are in the stores. A running chat is a virtual thread on one
  node. With `jllm.cluster=memory` (one node) its event buffer is in that process too. With `jllm.cluster=redis` no
  sticky routing is needed: the run holds a lease in Redis (a chat runs on one node at a time, a second start anywhere
  answers 409), its events are shared through Redis Streams (any node streams them, a reconnecting client catches up
  on any node), and cancel, steer and approval answers sent to any node reach the node that runs it. A run whose node
  dies goes on on another node: its lease expires within 5 seconds, the other nodes look every 2 seconds for such runs
  and the first to take the lease continues it from the last finished step (event `run_failover`, `AUDIT`
  `run.failover`, metric `jllm.runs.failovers`). A node that shuts down (a rolling upgrade) hands its runs over the
  same way: they stop there without writing the chat, and another node continues them once the node is gone. A call the dead node did not finish is not run again: it is reported to
  the model as interrupted (a read-only one changed nothing; a file edit was undone when the workspace was put back to
  the snapshot of the last step, else it may be half done; a shell command, script, sub-agent or outside call may have
  had effects outside the workspace) and the model decides. The workspace is put back only when the dead node took a
  step snapshot at its last step (docker sandboxes, `perStep` on); otherwise it is left as it is. Lost with the node:
  messages queued for the run (steering, follow-ups), its open dialogs (their calls are reported as interrupted), its
  sub-agents, a declined compaction rewrite (it may be offered again), the calls rejected in the run (they may be asked
  again), and the trace or span it had open (the new node opens new ones). The spend reserved for the interrupted turn
  stays counted until the spend is reset or the period ends. A run that lasts over a day cannot fail over.
- Limit, split run: a node cut off from Redis for longer than the 5-second run lease is not stopped at once. It keeps
  running its turn while another node takes the run over, so for that window both nodes may call the model and run
  tools (shell commands, file edits, outside calls) for the same turn, on the same workspace. The first node stops its
  run only when it reaches Redis again. The chat history is not overwritten: each chat row carries a version and every
  save is conditional on it, and a run's history save is refused once another writer changed the log the run started
  from: the first of the two saves wins. The refused node logs an error and its run ends with an error event. Either
  node may save first: the taking-over node restarts the turn from its last finished step, so a cut-off node that is
  near the end of the turn finishes first and its history is the one kept, while the taking-over run ends with the
  error (the [multi-node test](open-test-recipes.md#multi-node-test) shows this case). What the stale run did outside the history (tool effects, workspace changes, spend) is not undone. Keep
  the network between the nodes and Redis reliable (Redis next to the nodes, a highly available Redis, alerting on
  `/api/health/ready` and on the Redis errors of the admin health detail) so this window stays rare; jllm does not
  fence the stale node's tool calls.
- Flows survive restarts: a waiting run resumes without repeating finished steps, and a run that was walking when its node stopped goes on when that node starts again, or on another node once the node is no longer alive ([Runs, history and resume](../guides/workflow.md#12-runs-history-and-resume)).
- Cluster coordination: `jllm.cluster=memory` (default) keeps sign-in handshakes, sign-in locks, rate-limit counters,
  sweep leadership and settings change signals in one process. `jllm.cluster=redis` shares them through Redis 6.2 or
  later ([jllm-cluster-redis-spring-starter](../../libs/frameworks/jllm-cluster-redis-spring-starter/README.md), shipped in
  `lib-ext/cluster`): an OIDC or OAuth callback may reach any node, a sign-in lock and a rate limit hold over every node,
  the user expiry sweep and the scheduled backup run on one node per period, and a settings change (kill switches,
  maintenance, disabled users, providers) reaches every node at once. It needs `jllm.store=sql`; the start fails
  otherwise. Redis holds no durable data: a restart of Redis loses locks, counters and pending sign-ins only. When Redis
  is down, sign-in locks fail closed, rate limits fail open (counted, `fail-open` in the admin health detail), sweeps
  skip the cycle, and `/api/health/ready` reports not ready. With several nodes `jllm.backup.dir` must be storage every
  node mounts, and the `jllm.retention.*` sweep runs on one node per day. While Redis is down no run starts (503), an
  approval answer sent to a node that does not show the dialog is refused (503), and a stream gets the events of the
  runs of its own node only. `execution.serializeRuns` and `maxParallel` count per node. The chats of the
  `shared-local` sandbox keep their files on one node and still need sticky routing.
- Sandbox containers need no sticky routing: any node reaches any user's container through the `sandbox_leases` table
  of the SQL store (see [Several web nodes](../guides/sandbox.md#several-web-nodes)). `jllm.cluster.node-id` (default:
  the host name) names each node; it must be stable across restarts and unique among the live nodes (a duplicate is
  refused at start; one started while Redis was down stays not ready and takes no work), so two processes on one host
  need their own. With `jllm.cluster=redis` a node that dies has its
  containers taken over at once, and the docker host sweep (`jllm.sandbox.sweep-minutes`, default 5) runs on one node
  per host.
- Redis high availability (sentinel, Redis Cluster, a managed service) is the operator's choice; jllm connects to the
  one URL of `jllm.cluster.redis.url` and survives a Redis restart as described above (leases and streams are taken
  again, nothing durable is lost). The PostgreSQL (or MySQL) server and the S3 store are the operator's to make highly
  available too.
- Each node exports its own metrics ([Observability](observability.md)): runs in progress on it, its containers per
  docker host, snapshot size and lag, failovers it took, its Redis errors and fail-open count.
- Multi-node test: `test/stack/cluster_nodes.py` runs three nodes on one Redis, PostgreSQL, MinIO and Docker host and
  kills nodes and cuts services on purpose ([Multi-node test](open-test-recipes.md#multi-node-test)).

## Health probes

- `GET /api/health/live`: 200 `{"status":"up"}` while the process answers.
- `GET /api/health/ready`: 200 `{"status":"ready"}` or 503 `{"status":"not-ready"}`. No detail (no versions, hosts or
  errors). Checks: the store (SQL `SELECT 1`, or the data directory writable), the default provider configured and
  known (no call to the provider), the main Docker host and the workspace snapshot store (only when a role uses a
  docker sandbox), the cluster backend (Redis, with `jllm.cluster=redis`) and, when present, the maintenance mode of
  the backup procedure.
- Both are anonymous and exempt from the default-password gate; each check has a timeout (`jllm.health.timeout`, seconds,
  default 2) and results are cached for 5 s, so probes cannot load the store or the Docker host.
- `GET /api/admin/health`: the same checks with status, duration and error text, for administrators only.

Reverse proxy (nginx): `proxy_pass` the paths as any other and use `/api/health/ready` for the upstream check
(for example `health_check uri=/api/health/ready;` in NGINX Plus, or an external monitor).

Compose (the example in `deploy/compose` has it):

```yaml
services:
  jllm-web:
    healthcheck:
      test: ["CMD", "curl", "-fsS", "http://127.0.0.1:8080/api/health/ready"]
      interval: 15s
      timeout: 5s
      retries: 3
      start_period: 30s
```

Kubernetes:

```yaml
livenessProbe:
  httpGet: { path: /api/health/live, port: 8080 }
  periodSeconds: 10
readinessProbe:
  httpGet: { path: /api/health/ready, port: 8080 }
  periodSeconds: 10
  failureThreshold: 3
startupProbe:
  httpGet: { path: /api/health/live, port: 8080 }
  failureThreshold: 30
  periodSeconds: 2
```

Do not use the readiness URL as liveness: a store outage should stop traffic, not restart the process.

## Upgrades

Releases have no compatibility layer: every breaking change is written in the release notes, so read them first. The SQL
schema upgrades itself at start (versioned `Schema` steps; a database newer than the server is refused); the file store has no schema.

1. **Pre-upgrade backup.** Administration, Backup and maintenance, or `POST /api/admin/backup`: take a backup with
   everything the pilot relies on (`includeChats`, `includeFiles`, and `includeSecrets` with a passphrase kept apart) and
   copy it off the host, together with a database backup of your own for SQL stores (a restore needs the same store kind
   and a compatible format; the archive format is versioned and an archive of another format version is refused).
   Check the `backup.create` audit record and the size.
2. Put the node in **maintenance** (`PUT /api/admin/maintenance {"mode":"on"}`): readiness goes to not ready, users get 503
   with `Retry-After`, running turns are drained.
3. Stop, replace the image or jar, start. The schema migrates at start. The node comes back **still in maintenance**
   (the flag is stored); check `GET /api/admin/health`, sign in as an admin, then leave maintenance.
4. **Rollback**: stop, start the previous image against a restored database backup (SQL schema steps are not reversed),
   then restore the pre-upgrade archive of that version if data of the section tables changed. Keep the pre-upgrade backup
   until the new version has run a day.

### Schema migration between releases

- The SQL schema has a version (table `schema_version`, one row). `schema.sql` creates a new database at the current
  version; an older database is brought up by the migration steps above its version, in order, under the schema lock, so
  several nodes may start together. Each step is idempotent: one interrupted half way runs again at the next start. The
  steps are listed in `Schema.STEPS` (`libs/core/jllm-sql`); each release's notes say the version range.
- Steps only go forward. A server refuses a database newer than itself (`The database schema is version N, newer than
  this server`): that is how a rollback without a database restore shows up.
- Tested: `AbstractSqlStoresTest` sets a database back to versions 6, 7 and 9 and checks that the start reaches the
  current version and that a second start changes nothing. It runs on SQLite in the normal build; the MySQL and
  PostgreSQL container tests extend the same class and need Docker (not run for these notes). Not tested: a migration
  between two real released artifacts. Rehearse the upgrade on a copy first: restore the pre-upgrade backup into a spare
  instance of the same store kind and start the new version on it.
- The file store (`jllm.store=file`) has no schema; the release notes say when a file layout changes.

### Release notes

[RELEASE-NOTES.md](../../RELEASE-NOTES.md) will list every breaking change per release once releases are used by others
(there are no compatibility shims); until then see `git log` and the tags. Read the history between your version and the
target before step 1.

### Rollback checklist

1. Maintenance mode on, stop the new version.
2. SQL: restore the database backup taken before the upgrade (the old server refuses the migrated schema); file store: restore the data directory.
3. Start the previous image or jar. Restore the pre-upgrade archive only when sections held by the backup procedure (settings, users, roles, plugin storage) changed after the upgrade and you want them back as of the backup.
4. Check `GET /api/admin/health`, leave maintenance, tell users that work since the upgrade is lost.
5. Record why in the incident log; keep the failed version's logs.

## Container image and compose

`docker/web/Dockerfile` builds the `jllm-web` image; `docker/build-web-image.sh [tag] [--skip-maven]` packages the
jar, stages it with the SQL store jars and the PostgreSQL driver manifest, and runs `docker build` (tag `jllm-web:<version>`).

| Property | How |
|---|---|
| Base | `eclipse-temurin:21.0.9_10-jre-noble` pinned by digest in the `BASE` build argument (change tag and digest together; the weekly [supply-chain](../../.github/workflows/supply-chain.yml) job scans the image) |
| Non-root | uid/gid 10001, no login shell; the application files in `/opt/jllm` are read-only for it |
| Read-only root file system | run with `read_only: true` / `--read-only`; writable: the volume `/data` (`webauth`, `chats` and the sandbox work directories) and a tmpfs `/tmp` |
| Secrets | none in the image. `JLLM_TOKEN_KEY`, the database password and model keys come from the environment at run time; the server listens on `0.0.0.0` and so refuses to start without `JLLM_TOKEN_KEY` |
| Database | the SQL store (`jllm.sql.*`; PostgreSQL driver downloaded at build time and checked against its SHA-256 manifest). Properties can be given as environment variables (`JLLM_SQL_URL`, `JLLM_WEB_PUBLIC_URL`, ...) |
| Health check | `HEALTHCHECK` on `/api/health/ready` (see [Health probes](#health-probes)). Ready needs a provider: the default provider chosen in admin or `JLLM_PROVIDER`; until then it answers 503 and the container is `unhealthy` |
| Not in the image | GraalJS (`run_js`: mount a `lib-ext` folder and extend `-Dloader.path`) and the Docker CLI: the Docker sandbox needs a Docker host reachable by the CLI, which this image does not carry, so roles with `docker-isolated` or `docker-open` are not usable in it. Build a derived image with the Docker CLI and `DOCKER_HOST` (TLS, [SANDBOX](../guides/sandbox.md)) for that |

Compose example: `deploy/compose/` (`compose.yaml`, `Caddyfile`, `.env.example`, `postgres-init/`, `litellm-config.yaml`).
It takes its whole configuration from the environment and starts with the default settings; the administrator
configures the rest in the admin screens.

For a stack that starts already configured, the [guided setup](../getting-started/setup-wizard.md#docker-compose-bundle-web)
writes a Docker Compose zip from its draft: the image with the jar, `lib-ext` and plugins, the database filled with the
settings, roles and users of the wizard, the same proxy and hardening as here, a `.env` with generated secrets and,
for 2 to 8 nodes, Redis and a MinIO snapshot store. It has no LiteLLM or Keycloak profile.

The compose images (PostgreSQL, Caddy, LiteLLM, Keycloak) are pinned by `tag@sha256:digest` (the multi-arch index digest). To
update one, change tag and digest together: `docker buildx imagetools inspect <image:tag>` prints `Digest:`, or without Docker
`curl -sI -H "Accept: application/vnd.oci.image.index.v1+json" https://<registry>/v2/<repo>/manifests/<tag>` and read
`Docker-Content-Digest` (ghcr.io needs an anonymous token from `https://ghcr.io/token?scope=repository:<repo>:pull`). The
Docker bundle of the guided setup (`DockerBundle`) pins the same base, PostgreSQL and Caddy images, and a test of
`jllm-setup` fails when they differ from `docker/web/Dockerfile` and `compose.yaml`: update both. LiteLLM and
Keycloak no longer take `LITELLM_TAG` / `KEYCLOAK_TAG`.

The compose images (PostgreSQL, Caddy, LiteLLM, Keycloak) are pinned by `tag@sha256:digest` (the multi-arch index digest). To
update one, change tag and digest together: `docker buildx imagetools inspect <image:tag>` prints `Digest:`, or without Docker
`curl -sI -H "Accept: application/vnd.oci.image.index.v1+json" https://<registry>/v2/<repo>/manifests/<tag>` and read
`Docker-Content-Digest` (ghcr.io needs an anonymous token from `https://ghcr.io/token?scope=repository:<repo>:pull`). LiteLLM and
Keycloak no longer take `LITELLM_TAG` / `KEYCLOAK_TAG`.

```sh
docker/build-web-image.sh
cd deploy/compose
cp .env.example .env          # set JLLM_TOKEN_KEY and POSTGRES_PASSWORD (openssl rand -base64 32), JLLM_HOST, JLLM_PUBLIC_URL
docker compose up -d          # jllm-web + postgres + caddy
docker compose logs jllm-web | grep "Generated password"   # the admin password, logged once
```

- Only the proxy publishes ports (80 and 443 by default; `JLLM_HTTP_PORT` and `JLLM_HTTPS_PORT` change them). The web
  and the database sit on networks the proxy alone reaches; the `internal` network has no route out. Every container
  drops all capabilities and has `no-new-privileges`; the root file system is read-only except for the `litellm` and
  `keycloak` profiles (Prisma and the Quarkus build write at start; use a pre-built Keycloak image to make it read-only).
- `jllm-web` has the health check of the image; the proxy waits for it to start, not to be healthy, so the administrator
  can reach the UI to choose the default provider.
- The proxy address is fixed (`172.29.0.10` in the `edge` subnet) and the subnet is in `JLLM_WEB_TRUSTED_PROXIES`, so the
  sign-in throttle reads `X-Forwarded-For` from Caddy.
- Profile `litellm`: LiteLLM proxy with its own database in the same PostgreSQL ([LiteLLM](../guides/litellm.md)). Set
  `LITELLM_MASTER_KEY`, `LITELLM_DB_PASSWORD`, `JLLM_LITELLM_URL=http://litellm:4000` and `JLLM_LITELLM_MASTER_KEY=$${LITELLM_MASTER_KEY}`
  (a reference, never the key); edit `litellm-config.yaml`. It is not published; only `jllm-web` reaches it.
- Profile `keycloak`: Keycloak as OIDC broker under `/auth` of the same host (Caddy blocks `/auth/admin` and the master realm from
  outside: administer it through a tunnel to the container, or with a temporary port mapping). Set `KEYCLOAK_DB_PASSWORD`,
  `KEYCLOAK_ADMIN_PASSWORD`, create a realm and a client, then `JLLM_AUTH_MODE=oidc`, `JLLM_AUTH_OIDC_ISSUER`, `JLLM_AUTH_OIDC_CLIENT_ID`, `JLLM_AUTH_OIDC_CLIENT_SECRET`
  ([Identity and access](identity-and-access.md), [role mapping](idp-role-mapping.md)). The extra databases are created
  only when the PostgreSQL volume is empty (`postgres-init/`): to add a profile later create its role and database by hand.
- The compose file runs one node. For more, add a Redis service (6.2 or later) and give every `jllm-web` service
  `JLLM_CLUSTER=redis`, `JLLM_CLUSTER_REDIS_URL` and its own `JLLM_CLUSTER_NODE_ID`, the same `JLLM_TOKEN_KEY` and
  `JLLM_SNAPSHOT_KEY`, and list them all as upstreams of the proxy (no sticky sessions); the image carries the cluster
  jars in `lib-ext/cluster`. Point the snapshot store of the docker sandboxes at a shared S3 store, not the local
  folder. See [State and scaling](#state-and-scaling).

## TLS termination

The web app speaks HTTP and expects a proxy that terminates TLS ([hardening checklist](#hardening-checklist)). The compose
example uses Caddy. Recipe for any proxy:

1. Public host name `jllm.example.com`, `jllm.web.public-url=https://jllm.example.com` (OAuth redirects and the CSRF `Origin` check use it).
2. Certificates: on a public name Caddy gets and renews them from an ACME CA by itself (`JLLM_TLS=<contact e-mail>`; ports 80 and
   443 must reach the proxy). Internally, use your own CA's certificate files with `tls /certs/chain.pem /certs/key.pem`
   in the `Caddyfile` (mount them read-only), or `JLLM_TLS=internal` (Caddy's own CA, for tests only: browsers do not trust it).
3. Streams: the event streams (SSE) must not be buffered nor time out. Caddy needs `flush_interval -1` (set) and has no response
   timeout. nginx: `proxy_buffering off; proxy_read_timeout 1h; proxy_http_version 1.1; proxy_set_header Connection "";`.
4. Headers: pass `Host` and `X-Forwarded-For`/`X-Forwarded-Proto` (Caddy does), add `Strict-Transport-Security` (set), and do not
   strip the `Content-Security-Policy`, `X-Content-Type-Options` and `Referrer-Policy` the app sends.
5. `jllm.web.trusted-proxies` = the proxy's address or subnet; without it the sign-in throttle sees every user as the proxy.
6. Publish only the proxy; the app's port 8080 stays on the private network. Use `/api/health/ready` as the upstream check.
7. Verify: `curl -v https://jllm.example.com/api/health/ready` returns 200 over TLS, `http://` redirects to `https://`.

nginx equivalent of the Caddyfile:

```nginx
server {
  listen 443 ssl http2;
  server_name jllm.example.com;
  ssl_certificate     /etc/nginx/certs/chain.pem;
  ssl_certificate_key /etc/nginx/certs/key.pem;
  add_header Strict-Transport-Security "max-age=31536000" always;
  location / {
    proxy_pass http://jllm-web:8080;
    proxy_http_version 1.1;
    proxy_set_header Connection "";
    proxy_set_header Host $host;
    proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
    proxy_set_header X-Forwarded-Proto $scheme;
    proxy_buffering off;
    proxy_read_timeout 1h;
  }
}
server { listen 80; server_name jllm.example.com; return 301 https://$host$request_uri; }
```

## Docker sandbox

A role with a docker sandbox keeps one long-running container per chat (`chat` scope) or per user (`user` scope, admin
only) with an exec daemon inside; `hardened` profile for temporary users (no network, limits). `remote` runs the
containers on another host and uploads each workspace. Idle containers are stopped, backed up and removed by the role's
clean-up policy. Settings, the daemon's security and what is not yet in the admin UI are in
[SANDBOX](../guides/sandbox.md).

## Build

```sh
mvn -pl jllm-cli -am package        # one shaded runnable jar
mvn -pl jllm-web -am package        # Spring Boot jar
```

Libraries are published as `org.kendar.llm` artifacts; see [PUBLISHING](../reference/publishing.md).

Step-by-step hardening and enterprise setup: [Securing a jllm-web deployment](securing-and-enterprise-setup.md).
