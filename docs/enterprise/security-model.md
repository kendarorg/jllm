# Security model

What JLLM protects, what it does not, and which control to use for which risk. Everything here is a property of the
library; where the web application adds something, it says so.

> **Shipped defaults favour a quick start.** They are chosen so the product runs on one trusted machine, not as a security
> position. For anything shared or exposed build the configuration with the
> [guided setup](../getting-started/setup-wizard.md) at its Hardened level, which applies
> [Hardened configuration](hardened-config.md).

## Threats and controls

| Threat | Control | Where |
|---|---|---|
| The model, or text it read, asks for a destructive action | tool kinds, approval policy, `deny` rules, hooks | [Tool control](#1-tool-control) |
| The model reads or writes outside its workspace | path jail, sandbox | [Isolation](#2-isolation) |
| The model sends data to an unexpected host | per-host approval, `deny` rules, optional address guard (`web.blockLocalHost`) | [Network egress](#3-network-egress) |
| A user reaches tools or chats they should not | roles, per-user tool narrowing, chat access check | [Authentication and authorization](authn-and-authz.md), [Identity and access](identity-and-access.md) |
| Secrets leak through settings, logs or tool output | `env:` references, token store encryption, redaction hooks | [Secrets](#4-secrets) |
| Nobody can tell afterwards what the agent did | events, hooks, metrics | [Governance and audit](governance-and-audit.md) |

## 1. Tool control

Every tool call goes through one pipeline ([FLOW](../reference/flow.md), [TOOLS](../guides/tools.md#5-one-tool-call)):

1. Unknown tools are refused. Arguments are validated against the tool's JSON schema (`off`, `lenient`, `strict`).
2. `PRE_TOOL` hooks may deny, rewrite the input or add context.
3. The permission gate decides `ALLOW` or `ASK` from the tool **kind**, the mode and the rules.
4. `ASK` becomes an `approval_request` event with a preview. The run waits for your UI (600 s); a rejection is
   returned to the model as an error.

| Mechanism | Effect |
|---|---|
| Tool kind `READ_ONLY` / `FILE_EDIT` / `OTHER` | `OTHER` (shell, network writes) asks except in `auto`. The kind is a promise made by the tool author: mark custom tools honestly |
| Modes `default`, `plan`, `edit`, `auto` | what runs without asking. `plan` confines writes to a scratch directory |
| `permissions.deny` regex rules | apply in **every** mode and cannot be overridden by a chat grant; the model sees the rule that fired |
| unattended runs (CLI `--prompt`, piped input, CI; web role field `unattended`; flows `"unattended": true`) | every permission question is denied (`denied: unattended run, no one can approve <tool>`), `allow` rules still run; flagged tool output is rejected. Role `allowed-modes` limit the modes a user can select. The CLI-only `--dangerously-skip-permissions` allows every question except explicit `deny` rules; the web has no such switch |
| Visibility lists (`allowList`/`denyList`, `allowedPaths`/`denyPaths`) | hidden MCP tools and REST operations never reach the model and cannot be called |
| `auto`-mode classifier | a fast model judges non-read-only calls; anything not judged safe asks |
| Tool grants | per chat, given by the user. A host that was not granted still asks, even after the chat has read untrusted output |
| Non-interactive runs | an `ASK` becomes a refusal. Flows marked `unattended` never ask |
| Role `approval: whitelist` | a tool the role grants (`tools`) runs without a question. It is an approval mode, not an unattended switch, and it never widens: hooks, `deny` rules, `toolPermissions: deny` and `ask`, settings rules that ask, untrusted tool output in the chat and writes to configuration (`.jllm/`, `.git/`, instruction files) still win; a tool the role does not grant is unavailable (not offered, and refused at dispatch). Sub-agents and `run_js` inner calls go through the same check of the same user. `"*"` in `tools` whitelists everything the role can reach: reserve it for roles you would give `approval: off`. Unknown `approval` values and `whitelist` on `admin` are refused |
| Flow tool limit (`allowedTools` in a flow or task, plus the user's own per-flow switches) | a run of a flow uses role tools ∩ `allowedTools` − the user's switched-off tools, and a task's own `tools` only narrows it further. The same enforcement point as the role's tools: not offered, refused at dispatch, not offered to the run's sub-agents, refused for `run_js` inner calls; the Google tools too. A child flow never widens its parent. Only an administrator may add, change or remove `allowedTools` (every save is compared with the stored definition, so editing the flow does not clear it); the user's switches are their own, narrow only, and are dropped when the flow is deleted. Hooks, deny rules, taint and whitelist approval are unchanged |
| Role `unattended` (typed field) | needs `approval: whitelist` and no question-asking tool in `tools`; every question that remains is denied. An unattended role is never linked to an identity provider account by email |
| Synchronous runs (`AgentHarness.execute`) | nobody can answer: a call that would ask is denied, the model gets the denial and goes on. A wall-clock timeout cancels the run, its sub-agents and scripts. The result lists each tool call as `ok`, `error` or `denied` |
| `task` fan-out | each sub-agent and each call has a required, positive timeout (`execution.subAgentTimeoutSeconds`, `subAgentBatchTimeoutSeconds`); a stuck sub-agent is cancelled and cannot hold the working-directory lock of a serial writer |
| `request_more_turns` (off by default) | extensions of the turn budget are capped in number and size; a caller's explicit budget is fixed; scripts cannot call it |

For your own tools, validate inside the tool as you would any user-supplied input. The model is an untrusted caller.

## 2. Isolation

| Level | Backend | Guarantee |
|---|---|---|
| File tools | path jail, always on | `read_file`, `write_file`, `edit_file`, `glob`, `grep` run in the JVM and cannot leave the chat's working directory (`..` rejected; a symlink or junction that leaves the directory follows `files.externalLinks`: the CLI default is read-only follow, the web app always refuses, see [tools](../guides/tools.md#links-that-leave-the-work-dir-filesexternallinks)) |
| no files, no `bash` | role sandbox `none` (web default) | every file tool and `bash` fails with an error the model sees |
| `bash` on the host | `local` sandbox (CLI default); on the web `shared-local` | `local`: **none**, commands run as the user of the JVM. `shared-local`: minimal environment, `bwrap` on Linux, none elsewhere |
| `bash` in a container | `docker` (CLI) or `docker-isolated` / `docker-open` (web role) (`RemoteExecSandboxExecutor`), optionally remote | one long-running container per chat (`chat` scope) or per user (`user` scope), `standard` or `hardened` profile; file tools go through it too, so no host path is used |
| Scripting | [`jllm-js`](../guides/js.md) | GraalJS with no host access of its own; reaches the world only through the tools the role allows, each under the usual approval rules |
| Scripting in a container | `jllm-js` strategy `container` (plugin `jllm-dockerjs`, opt-in per role) | the script runs in the sandbox container, not on the web node; the runner there is untrusted and only proposes tool calls, which the server checks against its own allow list, budget and gating before running them; fail closed (no in-process fallback); image pinned by digest; no isolate needed on this path. See [`run_js`](../guides/js.md#container-strategy) |

For untrusted input or multi-user hosting, use `docker` (on the web `docker-isolated` for the role; `chat` scope for untrusted chats) or the JavaScript sandbox, and withhold `bash`
from roles that do not need it. The daemon listens on `127.0.0.1` only, requires a per-container token compared in
constant time, and strips `JLLM_*` variables from the commands it runs ([SANDBOX](../guides/sandbox.md#security)).
It does not protect against code already inside the container, and a local daemon speaks plain http on loopback. A remote host is served over TLS by default: the daemon makes a self-signed certificate that jllm pins by fingerprint (read through `docker exec`), plus the per-container token; `sandbox.docker.allowInsecure=true` is the explicit plain-http opt-out. Restrict the port with `bindAddress` / `allowedClients` and a firewall.

## 3. Network egress

![Per-host approval in jllm-web: allow once, allow the host and subdomains for this chat, or reject](../images/tools_auth_web.png)

- `web_fetch` and `web_download` ask before contacting a host. The user may grant a host
  and its subdomains for one chat. `web_download` writes a file, so it is also gated like `write_file` (approval,
  plan-mode scratch copy), and a `write_file` permission rule covers it too. A redirect to another host asks again; https to http redirects are refused.
- `web.blockLocalHost` (default `true`; set `false` to reach local services) refuses loopback, link-local (cloud metadata), private and any-local addresses on the first URL and on every redirect, before the host question; `web.blockExtraAddresses` adds IPs, CIDRs, hosts and `*.suffix` entries. A name that cannot be resolved is refused, and the checked addresses are pinned for the connection, so DNS rebinding is not followed. Only these two tools are guarded.
- An invalid TLS certificate asks separately, for that one call and host only.
- `web_search` and `wikipedia_search` call fixed hosts.
- MCP servers and REST APIs are reachable only if listed in the settings.
- To remove web access entirely, add `deny` rules for the web tools or leave them out of the role.
- The `local` sandbox has no network, memory, CPU or process limits and is for trusted single-user use only.
  The `hardened` docker profile has no network by default (`sandbox.docker.network: none`); `standard` uses docker's default
  network ([SANDBOX](../guides/sandbox.md#profiles)).

## 4. Secrets

- Settings accept `${ENV_VAR}` references; web user credentials are `env:NAME` references only.
- With the SQL store (`jllm-sql-spring-starter`) the tokens are rows of `oauth_tokens`: encrypted with `JLLM_TOKEN_KEY`
  when it is set, in clear otherwise (an invalid key stops the start); login sessions keep a hash of the token. The
  database password comes from `jllm.sql.password` (use `${ENV}`). `JLLM_TOKEN_KEY` is base64 of 32 random bytes and
  must be the same on every instance sharing the database; losing it makes the stored tokens unreadable. The SQL drivers
  (MySQL, PostgreSQL) are downloaded by `fetch-sql-driver` and checked against pinned SHA-256 sums before loading.
- No `JLLM_TOKEN_KEY` means clear-text tokens, in the file and the SQL store alike. The web server logs a loud WARN
  at startup and refuses to start when it is exposed (`jllm.web.use-real-password=true` or a `server.address` that is
  not loopback; unset, `0.0.0.0` and `::` are not) unless `jllm.web.allow-unencrypted-tokens=true`.
- OAuth tokens of MCP servers and REST APIs live in a `TokenStore`: a file encrypted with `JLLM_TOKEN_KEY` when there
  are users, the OS secret store (macOS Keychain, Windows DPAPI, Linux Secret Service) for one user, or your own
  implementation such as a database ([MCP](../guides/mcp.md#6-token-storage)).
- Per-user sources use that user's own token, so a call acts with the rights of the person behind the chat. A missing
  login is a tool result asking the user to connect; the tool list never changes mid-chat.
- The harness does not redact tool output by itself. If tools can return secrets, add a `POST_TOOL` hook.

## 5. Web application

`jllm-web` is the web front end: password and OpenID Connect sign-in, roles, per-user tool narrowing and lockout
after repeated failed sign-ins. It does not terminate TLS; put it behind your reverse proxy. Defaults and controls:
the release listens on `127.0.0.1` only (`server.address`); a user still on the default password (password = login) is
held to the password change by the server (`403 password_change_required`, loopback exempt only when the server is bound
to loopback, no forwarding header is present and `jllm.web.enforce-password-change-on-loopback` is not true);
`jllm.web.use-real-password=true` replaces default passwords with random ones; every response carries a
`Content-Security-Policy` (`jllm.web.content-security-policy`), `X-Content-Type-Options` and `Referrer-Policy`; chat
ownership is checked on the id the framework matched (not on the raw URI), and the chat list is filtered in the store. See
[Identity and access](identity-and-access.md) and [Deployment](deployment.md).

Run limits (sub-agent and `task` timeouts, `request_more_turns`) are a resource control: global values plus an optional per-user override, both written only through the admin endpoints (403 for others), range-checked (timeouts at most 86400 s, extensions at most 100, turns per extension at most 1000), and resolved per run from the chat owner's policy, so a user cannot raise their own and a change applies without a restart.

Web sign-in hardening (see `jllm-web/README.md`): admin-made passwords are checked or one-time generated; 3 failed
sign-ins lock a login for 30 minutes (admin unlock), atomic and bounded; `X-Forwarded-For` only from `jllm.web.trusted-proxies`;
`Origin`/`Sec-Fetch-Site` check on state-changing requests; absolute session lifetime; stored tokens bound to user and source;
OIDC never links admin or unattended accounts by email (set `allowed-domains`); MCP OAuth discovery needs HTTPS and a matching
issuer; MCP, sandbox-daemon and backup answers are size-capped; each standard container has its own network; `run_js` needs the
isolate (no silent fallback); a role on the `container` strategy needs the container instead and never falls back to in-process.

## 6. What it does not cover

- **Prompt injection is not solved.** The controls above limit what an injected instruction can do; they do not stop a
  model from being persuaded. Treat every tool result as untrusted and keep write and network tools behind approval.
- Skills, instruction files, agent prompts and the free text of the settings are scanned when loaded for hidden
  Unicode, injection phrasing and download-and-run or exfiltration patterns. A finding is logged and shown to the
  user (never stored nor sent to the model), but the file is **loaded anyway**: the scan is a heuristic warning, not
  a filter ([Suspicious content](../reference/usage.md#suspicious-content-in-loaded-files)). Review shared skills and
  project instruction files like code.
- On the CLI, MCP stdio servers run as child processes of the JVM user, outside any sandbox. The web host ignores
  them (warning in the log); only streamable-HTTP servers are used there.
- Model providers receive whatever is in the context. Choose the provider and its data terms yourself, or use a local
  OpenAI-compatible endpoint.
- Chat history is not encrypted at rest (files under `.jllm/history`, or the `messages` column with the SQL store). Use
  disk or database encryption, or your own `ChatSessionStore`.
- IdP role mapping is off by default and evaluated at sign-in only: a group removed at the identity provider applies at the
  next sign-in, bounded by `role-mapping.max-age` ([IdP role mapping](idp-role-mapping.md)).
- **The LiteLLM master key reaches the web node (accepted).** jllm-web creates, updates and deletes one LiteLLM key per
  user and reads their spend, and it does so with `LITELLM_MASTER_KEY` (`compose.yaml` passes it to the `jllm-web`
  service; the `${ENV_VAR}` reference only keeps it out of the settings files). A compromised web node can therefore mint
  keys with any budget and bypass every LiteLLM limit. This is accepted for the pilot. Mitigate by restricting network
  access to the LiteLLM admin routes and by rotating the master key after any suspected compromise of the web node. See
  [LiteLLM](../guides/litellm.md).
- There has been no external security audit.

Step-by-step hardening and enterprise setup: [Securing a jllm-web deployment](securing-and-enterprise-setup.md).

Docker sandbox threat model, acceptance criteria and incident outline: [Threat model and acceptance](threat-model-and-acceptance.md).
