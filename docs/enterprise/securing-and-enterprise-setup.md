# Securing a jllm-web deployment

> **Defaults favour a quick start, not a security position.** Several shipped defaults suit one
> trusted machine (default passwords unless `use-real-password`, `scope` per role,
> `approval` modes, `web.blockLocalHost` as the only egress control). Nothing here is a law: every one is a setting.
> A copy-paste configuration with the strictest value of each is in [Hardened configuration](hardened-config.md).

A practical order of work for exposing `jllm-web` to more than one person. Every setting below exists in the code or the
release template; the reasoning is in [Security model](security-model.md), [Deployment](deployment.md) and
[Identity and access](identity-and-access.md). Property reference: [jllm-web README](../../jllm-web/README.md#configuration).
Anything not listed here is not implemented: see [Known gaps](#known-gaps).

**Build the configuration with the [guided setup](../getting-started/setup-wizard.md) (`jllm-setup`).** It writes the
store, the sign-in mode and the OIDC provider, the model providers, the image catalog, the roles (tools, sandbox kind,
limits) and the users, and its review lists every setting weaker than the chosen security level before it writes.
With a SQL store it starts jllm-web with `jllm.sql.seed=false`, so the seeded test users never exist. This page is
then the list of what to check in its result and of what it does not set: the properties of the server process in
sections [1](#1-bind-and-expose), [3](#3-secrets) and [6](#6-operations) (bind address, proxy, `JLLM_TOKEN_KEY`,
several nodes).

## 1. Bind and expose

The release template ships `server.address=127.0.0.1`: local only. The app does not terminate TLS.

| Setting | Use |
|---|---|
| `server.address` | keep `127.0.0.1` when a proxy runs on the same host; `0.0.0.0` only on a private network behind the proxy. Unset, `0.0.0.0` and `::` count as exposed everywhere below |
| `jllm.web.public-url` | external base URL, `https://jllm.example.com`. Needed for OIDC and for per-user OAuth sources (callback `<public-url>/oauth/callback`) |
| `spring.mvc.async.request-timeout=-1` | SSE streams must not time out |
| `server.servlet.context-path` | standard Spring property; authentication and the default-password gate apply under a context path too (covered by `DefaultPasswordEnforcementTest`) |
| `jllm.web.content-security-policy` | blank = built-in policy (`default-src 'self'`, no framing, `object-src 'none'`); any text replaces it; `off` removes it (do not, when exposed). `X-Content-Type-Options: nosniff` and `Referrer-Policy: no-referrer` are always sent |
| `JLLM_UPLOAD_MAX_FILE_SIZE`, `JLLM_UPLOAD_MAX_REQUEST_SIZE` | upload limits (env, default 100MB / 200MB) |

Session cookie `jllm_session`: HttpOnly, SameSite=Strict, Secure when the request is HTTPS, when
`jllm.web.public-url` starts with `https://` (the usual proxy setup, no further config), or when a peer listed in
`jllm.web.trusted-proxies` sends `X-Forwarded-Proto: https` (an untrusted peer's header is ignored). Spring's
`server.forward-headers-strategy=framework` also makes the container report HTTPS. Verify the cookie carries `Secure`
behind your proxy. `/api/**` responses carry `Cache-Control: no-store`.

Proxy requirements: TLS, no response buffering and no read timeout on `/api/chat/*/events`, do not strip the security
headers, add `X-Forwarded-For`.

```nginx
server {
  listen 443 ssl;
  server_name jllm.example.com;
  ssl_certificate     /etc/ssl/jllm.crt;
  ssl_certificate_key /etc/ssl/jllm.key;
  client_max_body_size 200m;
  location / {
    proxy_pass http://127.0.0.1:8080;
    proxy_set_header Host $host;
    proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
    proxy_set_header X-Forwarded-Proto $scheme;
    proxy_buffering off;
    proxy_read_timeout 1h;
  }
}
```

```caddy
jllm.example.com {
  reverse_proxy 127.0.0.1:8080 { flush_interval -1 }
}
```

Caddy sets `X-Forwarded-For` and `X-Forwarded-Proto` itself.

### Loopback exemption caveat

A user still on the default password is blocked from everything except changing it (`403 password_change_required`),
but requests from the loopback address are exempt. A proxy on the same host that adds no forwarding header, an SSH or
cloud tunnel, or a sidecar makes remote requests look local. The exemption is already off when `X-Forwarded-For`,
`Forwarded` or `X-Real-IP` is present, or when `server.address` is not loopback. Behind anything else set
`jllm.web.enforce-password-change-on-loopback=true`.

## 2. Identity

| Setting | Effect |
|---|---|
| `jllm.web.use-real-password=true` | at startup every user on the default password (password = login) gets a random 24-character one. The admin password is logged once at WARN; other users are only logged as generated, reset them in the admin screen. Never regenerated; OIDC-linked users skipped. Also counts as "exposed" for the token key check |
| `jllm.auth.mode` | `password` (default), `oidc`, `both` |
| `jllm.auth.oidc.*` | `name`, `issuer`, `client-id`, `client-secret` (`env:NAME` only), `scopes`, `allowed-domains`, `auto-provision`, `default-role`, `max-users` (cap on total users, auto-provision refused above it; default 0 = no cap), `expires-after-days` (expiry of an auto-provisioned user; default 0 = never) |
| `jllm.web.abuseContact` | where to report abuse: an `https:` or `mailto:` link or an email address; shown as "Report abuse" in the page footer. Default none |
| `jllm.auth.oidc.role-mapping.*` | `enabled` (false), `claim` (`groups`), `on-no-match` (`default`, `keep`, `refuse`), `allow-admin` (false), `max-age` (none): roles from IdP groups, see [IdP role mapping](idp-role-mapping.md). Initial values; the admin screen can store others, which win |

Passwords are PBKDF2 (210000 iterations); 3 failed sign-ins lock a login from an address for 30 minutes, 100 attempts in 10 minutes lock an address for 10 minutes (429; an admin can unlock a login); changing a password
signs out the user's other sessions; minimum 8 characters.

OIDC (authorization code + PKCE, one identity provider):

```properties
jllm.web.public-url=https://jllm.example.com
jllm.auth.mode=oidc
jllm.auth.oidc.issuer=https://idp.example.com/realms/x
jllm.auth.oidc.client-id=jllm
jllm.auth.oidc.client-secret=env:JLLM_OIDC_SECRET
jllm.auth.oidc.allowed-domains=example.com
jllm.auth.oidc.auto-provision=true
jllm.auth.oidc.default-role=guest
```

Register `<public-url>/auth/oidc/callback` exactly. Discovery and token endpoints must be HTTPS; startup fails naming the
key if something is missing. Users link by `issuer#sub`, or on first login by a verified email equal to exactly one
unlinked user's email. By default the identity provider never changes a role and an administrator assigns roles; the
[IdP role mapping](idp-role-mapping.md), off by default, sets the role from the token's groups at each sign-in
(never the admin role unless `allow-admin`, never demoting the last admin; a linked user's role is set at each identity provider
sign-in, password sign-ins do not change it; the break-glass admin signs in with its password, or is not linked to the
identity provider). With mapping on, set `max-age` so a group removed at the identity provider takes effect within hours.
With `auto-provision` use a least-privilege `default-role`. Mode `oidc` disables `/api/login`.

### Roles and permissions

Roles are `permissions/<role>.json` (files) or rows (SQL): `{tools, readOnly?, approval?, unattended?, toolPermissions?, <settings>...}`.
Every other top-level key is a role setting: free JSON per feature (`sandbox` is one; unknown keys are kept), key
`[a-z0-9_-]{1,64}`, at most 64 KB and 16 levels in all (`roles.settings` in SQL).
One role per user; `admin` always has every tool and cannot be deleted. `sandbox` is `none` unless an administrator sets
it (see [Sandbox](#sandbox)), and without a sandbox a role has no file tools and no `bash`, whatever its `tools` say.

| Role (shipped) | Tools |
|---|---|
| `admin` | everything |
| `poweru` | `run_js`, `bash`, file tools, web tools |
| `guest` | `run_js`, `web_search`, `wikipedia_search`, `web_fetch`, `web_download`, `web_allowed`; `bash` denied |
| `reader` | `run_js`, read-only file tools |

- `tools` accept patterns (`mcp__docs__*`, `billing__*`). `toolPermissions` sets `allow`, `ask` or `deny` per tool.
- `approval: "whitelist"` is the safe way to run a role without a human: the tools in `tools` run without a question,
  everything else is unavailable, and hooks, `deny` rules and permissions, untrusted tool output and writes to
  configuration still stop or ask. Add `"unattended": true` (needs `whitelist`) so that whatever would still ask is denied
  instead of waiting. List tools explicitly: `"*"` whitelists everything the role can reach. `admin` cannot be a whitelist.
- `approval: "off"` removes approval prompts for the role. Never set it on `admin` or on any role with `bash`, write or
  web tools. The template admin has no `approval` key; keep it that way.
- Users can switch tools off for themselves (`disabledTools`), never on. Give `bash` only to roles that need it.
- Per-user MCP/REST credentials: `"credentials": {"mcp:docs": {"Authorization": "env:DOCS_TOKEN"}}`; only `env:` values
  are read. Per-user OAuth is the default for sources with `oauth` (needs `jllm.web.public-url` and a token key).
- Chats belong to their creator (others get 404); admins see all chats.

## 3. Secrets

| Item | Rule |
|---|---|
| `JLLM_TOKEN_KEY` | base64 of 32 random bytes: `openssl rand -base64 32`. Encrypts stored OAuth tokens (AES-GCM) in the file and SQL stores. Same value on every instance sharing a store. Losing it makes stored tokens unreadable |
| Rotation | set the new key in `JLLM_TOKEN_KEY` and the old one in `JLLM_TOKEN_KEY_OLD`. An invalid key stops the start |
| `TokenKeyGuard` | no key and exposed (`jllm.web.use-real-password=true` or non-loopback or unset `server.address`): refuses to start. No key and local-only: starts with a loud WARN |
| `jllm.web.allow-unencrypted-tokens=true` | overrides the refusal; clear-text tokens, WARN stays. Do not use on a shared host |
| Model provider API key | `jllm.api-key=${ANTHROPIC_API_KEY}` or the `<PROVIDER>_API_KEY` env var; never a literal in a file. One shared key, unless users enter their own or LiteLLM issues per-user keys ([provider auth](../guides/provider-auth.md)) |
| `jllm.sql.password` | `${JLLM_SQL_PASSWORD}` |
| `jllm.admin.provider-env-allow` | which `${NAME}` the settings document may reference, for every writer (admin API, import). Default `*_API_KEY,*_API_TOKEN,JLLM_PROVIDER_*` also matches unrelated keys such as `STRIPE_API_KEY`; on a shared host use `JLLM_PROVIDER_*` only |
| OIDC secret, user credentials | `env:NAME` references only |

Keep secrets in the service manager's environment, not in `application.properties`. Tool output is not redacted by the
harness; add a `POST_TOOL` hook if tools can return secrets. Chat history is not encrypted at rest: use disk encryption.

## 4. Storage

The release defaults to SQL (`lib-ext/sql`); `jllm.store=file` keeps `webauth/` files. File mode: one instance only,
sessions in memory (a restart signs everyone out).

| Database | `jllm.sql.url` | Driver | Status |
|---|---|---|---|
| SQLite (default) | none, or `jdbc:sqlite:/var/lib/jllm/jllm.db` | bundled | supported; default file `<jllm.webauth-dir>/jllm.db`, else `data/jllm.db`; pool 1 |
| MySQL 8+ | `jdbc:mysql://host:3306/jllm?useUnicode=true&characterEncoding=utf8` | download, GPL | supported |
| PostgreSQL | `jdbc:postgresql://host:5432/jllm` | download | supported |

The dialect comes from the URL scheme alone. Other settings: `jllm.sql.user`, `jllm.sql.password`, `jllm.sql.pool`
(default 10 for non-SQLite), `jllm.sql.seed` (default `true`: a new database gets admin, poweru, guest with password =
name; combine with `jllm.web.use-real-password=true` or create users and set `seed=false`), `jllm.sql.driver-dir`.
Details: [jllm-sql-spring-starter](../../libs/frameworks/jllm-sql-spring-starter/README.md).

Drivers: run `fetch-sql-driver.sh|.cmd|.ps1 <mysql|postgres>` (or `setup`). In a release zip the jar lands in `lib-ext/`;
in a source checkout in `.downloaded-libs/<db>/<version>`. The SHA-256 is checked against a pinned manifest at download
and at load; a mismatch is refused. MySQL asks to accept the GPL terms. Only the driver of the URL is used.

Multi-instance:
- Same database, same `JLLM_TOKEN_KEY` everywhere; the schema is created at startup when missing (race-safe across instances).
- `jllm.cluster=redis` (Redis 6.2 or later) on every instance, each with its own stable `jllm.cluster.node-id`. Redis
  high availability (sentinel, Redis Cluster, a managed service) is the operator's choice: while Redis is down no run
  starts and readiness fails (see [Deployment](deployment.md#state-and-scaling)).
- A running chat runs on one instance; with `jllm.cluster=redis` every instance streams it and passes cancel, steer
  and approval answers to it, so no sticky routing is needed (see [Deployment](deployment.md)). With
  `jllm.cluster=memory` use one instance, or sticky routing per chat.
- Workspace files: with the docker sandboxes they are in the container (uploads included) and in the workspace snapshot
  store, which every instance must reach: S3-compatible, restic, or a `local` folder every instance mounts (see the
  [sandbox guide](../guides/sandbox.md#workspace-snapshot-store)); set the same `JLLM_SNAPSHOT_KEY` everywhere. The
  `shared-local` sandbox keeps them in the chats directory of one instance: pin its chats. Plugin storage (workflows'
  flows and runs included) is in SQL; with `jllm.store=file` it is `.jllm/plugin-data`.
- No importer from an existing `webauth/` folder.

Backups: use the built-in procedure, [Backup and restore](backup-and-restore.md), and run its manual restore exercise.
Also back up the database yourself for SQL stores, and keep `JLLM_TOKEN_KEY` separately from the backup.

## 5. Tool safety

### Web access (`settings.json`, section `web`)

| Key | Default | Effect |
|---|---|---|
| `web.blockLocalHost` | `true` (`false` to reach local services) | `web_fetch` and `web_download` refuse loopback, link-local (169.254.169.254), private, any-local, shared `100.64.0.0/10`, benchmark, reserved, multicast, broadcast, IPv6 `fc00::/7` and `fec0::/10`, and IPv6 forms carrying one of these IPv4 addresses (mapped, NAT64, 6to4, Teredo); checked on the first URL and every redirect |
| `web.blockExtraAddresses` | `[]` | more refused entries: IP, CIDR, host, `*.suffix` |

With any block active a name that cannot be resolved is refused, and the checked addresses are pinned for the
connection (DNS rebinding is not followed). The guard covers only `web_fetch` and `web_download`: MCP, REST sources,
OIDC and model calls are not guarded; put an egress proxy in front of the JVM to filter those. Also: every new host asks for approval (grantable per chat with subdomains); https to http redirects are refused; invalid certificates
ask separately. To remove web access, add `deny` rules or leave the tools out of the role.

### Sandbox

The sandbox is set **per role**, in Administration, Roles, Sandbox. The default is `none`: no file tools and no `bash`,
and every attempt fails with an error the model sees. plain `local` is rejected for roles; `shared-local` runs `bash` on the server with a minimal environment, confined with `bwrap` on Linux only (no confinement on Windows and macOS):
for trusted users only. For shared use give roles `docker-isolated` (hardened container) or `docker-open` (standard
container). `jllm.sandbox` is ignored on the web.

| Setting | Note |
|---|---|
| role kind | `none` (default), `shared-local`, `docker-isolated` (hardened profile: no network, limits; for temporary or untrusted users) or `docker-open` (standard profile: docker's default network) |
| role network | `docker-isolated` only: `none` (default) or `default`; `docker-open` ignores it |
| role scope | `chat` (default) or `user`. `user` is a **shared workspace**: one container for all of a user's chats, and `bash` can reach every chat directory in it by absolute path (only the file tools are jailed). Use `chat` for any isolation between chats |
| `sandbox.docker.*` | defaults of the containers: memory, cpus, clean-up; the image of a role comes from the admin's allowed images (Administration, Images) |
| remote daemon | `jllm.docker-remote=true`, `jllm.docker-remote-host`. The daemon is served over TLS with a certificate the daemon generates and jllm pins (needs `openssl` in the image), or your `sandbox.docker.tlsCert` / `tlsKey`; set `bindAddress` / `allowedClients` |
| `sandbox.docker.allowInsecure=false` | the default: refuses plain http to a non-loopback remote host; `true` is the explicit opt-out |
| `remoteHost: "https://..."` | TLS to a TLS-terminating proxy in front of the daemon; `sandbox.docker.trustStore` / `trustStorePassword` for a private CA |
| alternative | SSH tunnel with `remoteHost` = `127.0.0.1` |

The daemon listens on loopback, checks a per-container token and strips `JLLM_*` variables. It has no TLS and does not
protect against code already inside the container. Details: [Sandboxes](../guides/sandbox.md#security). Run the JVM as an
unprivileged user. The web host does not start MCP stdio servers: they are ignored with a warning in the log.

### Permissions

- Modes `default`, `plan`, `edit`, `auto`; kinds `READ_ONLY`, `FILE_EDIT`, `OTHER` (shell and network writes ask outside `auto`).
- `permissions.deny` regex rules apply in every mode and cannot be overridden by a chat grant. A regex on a shell
  command is a guard rail, not a boundary; use the Docker sandbox for containment.
- Taint tracking: after untrusted output (web, MCP) has entered a chat, a host that was not granted still asks. Taint of
  compacted results lasts until the next user message.
- File tools are jailed to the chat directory; real paths are resolved, so a symlink into a denied path is caught. The web
  app forces `files.externalLinks=none`.
- Put visibility lists (`allowList`/`denyList`) on every MCP server and REST API; mark read-only sources `readOnly`.
- Prompt-injection scanning of skills, instruction files and settings text is a warning only: the file still loads.
  Review shared skills like code.

Example settings fragment (rule syntax: [usage](../reference/usage.md#5-settings-file)):

```json
{
  "web": { "blockLocalHost": true, "blockExtraAddresses": ["10.0.0.0/8", "*.corp.example.com"] }
}
```

## 6. Operations

- Logging: startup WARN with the admin password once (`use-real-password`), WARN on missing `JLLM_TOKEN_KEY`, on a
  non-loopback plain-http remote sandbox, on `files.externalLinks` set to another value, and on missing GraalJS. Tool calls,
  approvals, sign-ins and admin changes go to the audit store ([Governance](governance-and-audit.md#audit-store)). Protect the
  startup log: it holds the admin password.
- SSE: each subscriber has a bounded queue; a slow client is dropped (`subscriber_dropped`) and reconnects with
  `?after=<seq>` to replay from the buffer. Text deltas are live only.
- Limits: `jllm.max-turns` (40), `jllm.max-tokens` (32000), `jllm.context-tokens` (100000), uploads, 50 own skills of
  64 KB per user, approval wait 600 s.
- Cost: provider `pricing` gives an estimate; role `cost-budget` limits it per user (admitted before each turn, one turn more than the limit is allowed, estimate only). Provider-side limits stay with the provider or LiteLLM ([Observability](observability.md#cost-control)).
- Updates: dependencies are pinned in the poms, SQL drivers and GraalJS by SHA-256 manifests; CI runs OWASP dependency-check
  and Trivy. The SQL schema upgrades itself at start (versioned steps); a database newer than the server is refused.
- Metrics and tracing: recipes in [Observability](observability.md).

## Known gaps

Not available yet, from the other pages of this section:

| Gap | Today |
|---|---|
| Rate limits and spend caps per user | requests, runs, tool calls, sandbox time, uploads and chats per user from the role setting `limits` ([per-role limits](role-limits.md#limits-per-user-rate-limits)), counted over every node with `jllm.cluster=redis` (token buckets in Redis, let through while Redis is down) or in memory with `memory`; per address limit for the sign-in endpoints; model spend and tokens stay in LiteLLM, estimated cost in `cost-budget` |
| Audit log | built in (`jllm.audit.store`, file or SQL, hash chain, `/api/admin/audit`); SIEM forwarding with `jllm.audit.siem.*` (SQL audit store only, durable: shipped from the table with a delivery cursor; `jllm-audit-siem`: Splunk HEC, Elastic bulk, syslog, HTTP JSON; see governance-and-audit.md) |
| Health and metrics endpoints | `/api/health/live`, `/api/health/ready` and `/api/admin/health` exist ([Deployment](deployment.md#health-probes)); metrics modules `jllm-micrometer` and `jllm-otel` ([Observability](observability.md)) |
| Deleting a user's data, data-subject export | done: user delete and the expiry sweep remove chats, files, workspaces, skills, plugin storage, tokens, sessions, sandbox data on every allowlisted host and the user row; `GET /api/admin/users/{id}/export` gives a zip ([UserLifecycle](../guides/sandbox.md#deleting-a-user-userlifecycle)). Left on purpose: audit records and settings backups (state it in the privacy notice); a docker host that is down is skipped and named in the audit, repeat the delete |
| Backups with tested restore | built in: [Backup and restore](backup-and-restore.md) (settings, users, roles, plugin storage, optionally chats, files and secrets; dry run, maintenance mode). Same store kind only. Automated restore tests on file, SQLite, PostgreSQL and MySQL; the manual restore exercise on the pilot store is not verified |
| Dependency scanning in CI | OWASP dependency-check in `ci.yml`, Trivy in `supply-chain.yml` |
| Tool-argument validator failure | the call is refused, WARN logged (`Input validator failed for tool ...`); alert on it ([Alerting](alerting.md)) |
| SAML, SCIM | no native SAML: reach a SAML IdP through a broker (Keycloak or similar) that speaks OIDC to jllm; one OIDC identity provider, IdP group to role mapping (off by default, role evaluated at sign-in only); no SCIM |
| Per-user model credentials | available (per-user provider keys, role setting `own-provider-keys`); LiteLLM per-user keys ([provider auth](../guides/provider-auth.md)) |
| Workspace files | docker sandboxes: the container and the workspace snapshot store (local folder, S3-compatible, restic; encrypted with `JLLM_SNAPSHOT_KEY`), reachable from every instance; `shared-local` sandbox: the chats directory of one instance |
| External security audit | none |

## Checklist

```properties
# application.properties
server.address=127.0.0.1                  # proxy on the same host; 0.0.0.0 only on a private network
server.port=8080
spring.mvc.async.request-timeout=-1
server.forward-headers-strategy=framework
jllm.web.public-url=https://jllm.example.com
jllm.web.use-real-password=true
jllm.web.enforce-password-change-on-loopback=true
jllm.auth.mode=oidc                       # plus jllm.auth.oidc.* with an env: secret
jllm.store=sql
jllm.sql.url=jdbc:sqlite:/var/lib/jllm/jllm.db
jllm.max-turns=40
```

- [ ] TLS proxy in front; SSE unbuffered, no read timeout; security headers kept; `X-Forwarded-For` set.
- [ ] `JLLM_TOKEN_KEY` set (same on all instances) and stored apart from backups; `allow-unencrypted-tokens` not set.
- [ ] No default passwords: `use-real-password=true` or OIDC only; admin password taken from the log and the log protected.
- [ ] `enforce-password-change-on-loopback=true` when anything forwards traffic without a forwarding header.
- [ ] No role has `approval: "off"`; roles that need files or `bash` have a docker sandbox, no role is `shared-local` on a shared Windows or macOS host, the rest stay `none`; `auto-provision` default role is least privilege.
- [ ] `web.blockLocalHost=true` and `blockExtraAddresses` for internal hosts.
- [ ] Docker sandboxes (daemon) for the roles that need them; remote daemon over the built-in TLS (`allowInsecure=false`, `bindAddress` / `allowedClients` set); JVM runs unprivileged.
- [ ] `permissions.deny` rules; visibility lists on every MCP/REST source.
- [ ] SQL store with driver fetched and verified; database credentials from `${ENV}`; `jllm.cluster=redis` if several instances, with Redis made as highly available as you need, a shared snapshot store (S3 or restic) and the same `JLLM_SNAPSHOT_KEY` on every instance; `scripts/test/cluster_nodes.py` run on the build.
- [ ] Audit store on (`jllm.audit.store`) and its retention chosen; backup and restore of database, workspaces and key tested.
- [ ] Known gaps above reviewed and accepted.
