# Hardened configuration

**The shipped defaults are not a security position and not a law.** They let the product start on one trusted machine
with no setup. Every value below is an ordinary setting: change it. This page puts the strictest value of
each security-relevant setting in one place, for a shared or exposed `jllm-web`. The reasoning and the full property list
are in [Securing a deployment](securing-and-enterprise-setup.md) and [Security model](security-model.md).

The [guided setup](../getting-started/setup-wizard.md) applies this page for you: its **Hardened** security level fills
what the draft leaves empty with the settings below, and its review asks to confirm each weaker choice. Use this page
to check the result, and for the `application.properties` values and the items
[outside the application](#outside-the-application), which the wizard does not set.

Hardened is not "secure by magic". It removes the permissive defaults; the [limits](#what-this-does-not-give-you) at the
end remain.

## Quick-start defaults

| Setting | Quick-start default | Hardened |
|---|---|---|
| `sandbox.docker.allowInsecure` | `false` (default): a remote daemon is served over TLS with a pinned certificate; `true` is plain http, WARN only | `false` |
| `jllm.docker-remote` | `false` (local Docker, loopback port) | keep `false`; if remote, `https://` `remoteHost` or an SSH tunnel |
| role `sandbox.scope` | `chat` in the code, `user` in `webSafe` (shared workspace) | `chat` |
| role `sandbox.kind` | `none` (no files, no `bash`) | `docker-isolated`, `network: none` |
| `jllm.web.use-real-password` | `false`: `admin/admin` style passwords | `true`, or OIDC only |
| `jllm.sql.seed` | `true`: seeded users, password = name | `false`, create users yourself |
| `server.address` | `0.0.0.0` when unset | `127.0.0.1` behind a TLS proxy |
| role `approval` | ask | never `off`; `whitelist` (with explicit `tools`) for roles that run without a human |
| `jllm.admin.provider-env-allow` | `*_API_KEY,*_API_TOKEN,JLLM_PROVIDER_*` | `JLLM_PROVIDER_*` |
| `web.blockLocalHost` | `true`, but only for `web_fetch` / `web_download` | `true` plus an egress proxy for everything else |
| tool input validator failure | the call is refused (WARN in the log) | watch the log |
| `jllm.auth.oidc.auto-provision` default role | admin decision | least privilege (`guest`) |

## `application.properties`

```properties
# Network: loopback behind a TLS proxy (nginx/Caddy, see the securing page)
server.address=127.0.0.1
server.port=8080
spring.mvc.async.request-timeout=-1
server.forward-headers-strategy=framework
jllm.web.public-url=https://jllm.example.com

# Identity: no default passwords, SSO only
jllm.web.use-real-password=true
jllm.web.enforce-password-change-on-loopback=true
jllm.auth.mode=oidc
jllm.auth.oidc.issuer=https://idp.example.com/realms/x
jllm.auth.oidc.client-id=jllm
jllm.auth.oidc.client-secret=env:JLLM_OIDC_SECRET
jllm.auth.oidc.allowed-domains=example.com
jllm.auth.oidc.auto-provision=true
jllm.auth.oidc.default-role=guest
jllm.auth.oidc.role-mapping.enabled=true
jllm.auth.oidc.role-mapping.max-age=4h

# Storage: SQL, no seeded users
jllm.store=sql
jllm.sql.url=jdbc:postgresql://db.internal:5432/jllm
jllm.sql.user=jllm
jllm.sql.password=${JLLM_SQL_PASSWORD}
jllm.sql.seed=false

# Secrets: only provider keys may be referenced from the settings document
jllm.admin.provider-env-allow=JLLM_PROVIDER_*
jllm.api-key=${ANTHROPIC_API_KEY}

# Limits
jllm.max-turns=20
jllm.max-tokens=16000
jllm.context-tokens=100000
```

Environment (service manager, never a file in the repository):

```
JLLM_TOKEN_KEY=<openssl rand -base64 32>   # same on every instance; keep apart from backups
JLLM_OIDC_SECRET=...
JLLM_SQL_PASSWORD=...
```

Do **not** set `jllm.web.allow-unencrypted-tokens`, `jllm.web.content-security-policy=off`, or any `approval: "off"`.

## Settings document (`settings.json`)

```json
{
  "sandbox": {
    "docker": {
      "profile": "hardened",
      "scope": "chat",
      "network": "none",
      "allowInsecure": false,
      "memory": "512m",
      "cpus": "1.0",
      "pidsLimit": 128,
      "user": "1000:1000",
      "cleanup": { "idleMinutes": 30, "action": "backup-remove", "retentionDays": 14 }
    }
  },
  "web": {
    "blockLocalHost": true,
    "blockExtraAddresses": ["10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "*.corp.example.com"]
  },
  "permissions": {
    "deny": ["bash(rm -rf .*)", "write_file(.*\\.env)", "web_download"]
  }
}
```

The `deny` rule syntax is in [usage](../reference/usage.md#5-settings-file); a regex on a shell command is a guard
rail, never a boundary. The container is the boundary.

If the Docker daemon is on another machine, also set `jllm.docker-remote=true` and give `remoteHost` as
`https://docker.example.org` (a TLS-terminating proxy in front of the daemon port) or `127.0.0.1` through an SSH tunnel
(`ssh -L <port>:127.0.0.1:<port> host`). With `allowInsecure=false` the harness refuses plain http to a non-loopback
host at start.

## Roles (`permissions/<role>.json`, or rows in SQL)

Per-chat containers, no network, approvals on, only the tools the role needs:

```json
{
  "tools": ["run_js", "web_search", "web_fetch", "bash", "read_file", "write_file", "edit_file", "glob", "grep"],
  "toolPermissions": { "bash": "ask", "web_fetch": "ask", "web_download": "deny" },
  "sandbox": { "kind": "docker-isolated", "scope": "chat", "network": "none" }
}
```

- `scope: "chat"`: one container per chat. With `scope: "user"` all chats of a user share one container and `bash` can
  read every sibling chat directory by absolute path (see [Scope](../guides/sandbox.md#scope-one-container-per-chat-or-per-user)).
  Use `user` only for a trusted, single-purpose workspace.
- Roles that do not need files or a shell: leave `sandbox` out (`none`) and `bash` out of `tools`.
- `shared-local` and `docker-open` are not hardened: no role gets them on a shared host.
- MCP: on the web only streamable HTTP servers run (stdio is ignored). Put `allowList`/`denyList` on every MCP server
  and REST API, mark read-only ones `readOnly`.

## Outside the application

These are not settings of JLLM; hardened needs them around it.

- **TLS proxy** in front, SSE unbuffered, no read timeout on `/api/chat/*/events`, security headers kept.
- **Egress proxy or firewall** for the JVM. `web.blockLocalHost` covers `web_fetch` and `web_download`, plus a text check on
  shell command lines (not a boundary); MCP, REST sources, OIDC and model calls are unguarded. Allow only the model provider, the IdP and approved MCP/REST hosts.
- **Run the JVM unprivileged**; the Docker socket stays out of the JVM's reach beyond what the sandbox needs.
- **Disk encryption** for the database and the chat workspaces: chat history is not encrypted at rest and tool output is
  not redacted (add a `POST_TOOL` hook for secrets).
- **Audit**: the audit store keeps admin changes, sign-in, approvals, tool calls and runs (`jllm.audit.store`,
  [Governance](governance-and-audit.md#audit-store)); protect its directory or table and check it with
  `/api/admin/audit/verify`. Protect the startup log: it holds the admin password.
- **Quotas**: per-user rate limits and spend caps do not exist. Enforce them at the proxy or at the model gateway.
- **Backups**: database, workspaces and `JLLM_TOKEN_KEY` (separately); test a restore.
- **Dependency scan** (`mvn org.owasp:dependency-check-maven:check`) on every release; it is not run in CI.

## What this does not give you

- Not a public multi-tenant service by itself: one OIDC identity provider, no external security audit, metrics only
  through the Micrometer or OpenTelemetry modules (no metrics endpoint of its own). Several instances need the SQL
  store, `jllm.cluster=redis` and a snapshot store every instance reaches; making Redis highly available is yours. See
  [Known gaps](securing-and-enterprise-setup.md#known-gaps).
- CLI: MCP stdio servers are child processes of the JVM user, outside the Docker sandbox. Treat them as trusted host
  software.
- A local daemon speaks plain http on loopback (a remote one is served over TLS, see the sandbox guide); protection against code already inside the container is the
  container's own limits.

## Checklist

- [ ] `allowInsecure=false`; remote Docker with the built-in TLS and `bindAddress` / `allowedClients` (or `https://` through a proxy, or an SSH tunnel).
- [ ] Every role with files or `bash`: `docker-isolated`, `network: none`, `scope: chat`.
- [ ] No default passwords, no seeded users, OIDC with a least-privilege default role.
- [ ] `JLLM_TOKEN_KEY` set; secrets from the environment only; `provider-env-allow=JLLM_PROVIDER_*`.
- [ ] Loopback bind behind TLS; egress proxy for the JVM; quotas at the gateway.
- [ ] No `approval: "off"`; visibility lists on every MCP/REST source.
- [ ] Audit hook, backups with a tested restore, dependency scan on release.
- [ ] [Known gaps](securing-and-enterprise-setup.md#known-gaps) reviewed and accepted.
