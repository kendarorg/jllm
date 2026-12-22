# Authentication and authorization: how it fits together

For the pilot administrator: who the user is, what a role grants, what mode and approval then change, and what is out
of reach. Everything here was checked against the code; the pages it links to hold the detail and the full property
lists. Not covered yet (planned, see [Known gaps](#known-gaps)): the executable scenarios, the LiteLLM and administration
sections of the original outline.

## 1. The chain at a glance

```mermaid
flowchart LR
  A[Transport: proxy, TLS, public-url] --> B[Sign-in: password or OIDC]
  B --> C[Session cookie jllm_session]
  C --> D[Gate: admin paths, maintenance, limits]
  D --> E[Role: tools, readOnly, approval, toolPermissions]
  E --> F[User narrowing: disabledTools]
  F --> G[Mode and approval per call]
  G --> H[Containment: path jail, sandbox, web guard]
  H --> I[Credential: shared, per user, OAuth]
  I --> J[Audit]
```

| Step | What decides | Setting or place | Detail |
|---|---|---|---|
| Transport | proxy terminates TLS; `X-Forwarded-For` is believed only from `jllm.web.trusted-proxies` (sign-in throttle and rate limits) | `jllm.web.public-url`, `server.address` | [Securing](securing-and-enterprise-setup.md#1-bind-and-expose) |
| Sign-in | `jllm.auth.mode` = `password` (default), `oidc`, `both` | `jllm.auth.oidc.*` | [section 2](#2-authentication) |
| Session | random token in cookie `jllm_session` (HttpOnly, SameSite=Strict, Secure on HTTPS); 7 days sliding, at most `jllm.web.session-max-age-days` (30) from sign-in | | [jllm-web README](../../jllm-web/README.md) |
| Gate | `/api/admin/**` needs an admin (403); in maintenance mode only admins pass (503); rate limits (429) | role setting `limits`, `jllm.web.rateLimit.anonymousPerMinute` | [Role limits](role-limits.md) |
| Role | one role per user: tool patterns, `readOnly`, `approval`, `unattended`, `toolPermissions`, free `settings` | Administration, Roles | [section 4](#4-authorization) |
| User narrowing | a user can switch tools and skills off for themselves, never on | `disabledTools`, `disabledSkills` | [Identity and access](identity-and-access.md) |
| Mode and approval | modes `default`, `plan`, `edit`, `auto` (limited by role setting `allowed-modes`); `permissions.deny` regex rules; per-chat grants | | [Security model](security-model.md#1-tool-control) |
| Containment | path jail, role sandbox, `web.blockLocalHost`, per-host approval | | [Securing](securing-and-enterprise-setup.md#5-tool-safety) |
| Credentials | see [section 5](#5-whose-credential-is-used) | | |
| Audit | `jllm.audit.store` | `GET /api/admin/audit` | [Governance and audit](governance-and-audit.md#audit-store) |

## 2. Authentication

| Method | Setup keys | What is verified | Not done |
|---|---|---|---|
| Password | users in the store; `jllm.web.use-real-password`, `jllm.sql.seed` | PBKDF2 hash; the same answer for an unknown login and a wrong password | no password policy beyond 8 characters |
| OIDC | `jllm.auth.oidc.issuer`, `client-id`, `client-secret` (`env:NAME`), `scopes`, `allowed-domains`, `auto-provision`, `default-role`, `max-users`, `expires-after-days` | authorization code with PKCE; ID token of the configured issuer; `email_verified` | one provider only; no SCIM; no back-channel or single logout (`/api/logout` ends the local session) |
| SAML | none: through a broker | the broker verifies the SAML assertion | native SAML is not implemented ([saml decision](#saml-through-a-broker)) |

Modes: `password` answers 404 on `/auth/oidc/*`; `oidc` answers 404 on `/api/login`; `both` allows either. A user who
leaves the IdP must also be disabled or deleted here: the IdP does not tell jllm.

**Lockout** (`LoginThrottle`: in memory and cleared by a restart with `jllm.cluster=memory`; in Redis, over every node, with `jllm.cluster=redis`, where it fails closed while Redis is down): 3 failed sign-ins of one login from one address lock
that pair for 30 minutes (429); an address that makes 100 attempts in 10 minutes is locked for 10 minutes. An admin can
unlock a login in the Users screen. Failed OIDC callbacks also count per address. Other endpoints: `jllm.web.rateLimit.anonymousPerMinute` (default 0).

**OIDC refusals** go to `/?authError=<code>`; the page shows a fixed text and the log has the detail:

| Code | Cause |
|---|---|
| `denied` | the provider returned an error |
| `invalid_token` | the ID token failed verification |
| `unknown_user` | no linked user, no single unlinked user with that email, no auto-provision, no email, or the matching account is an admin or an unattended-role account (never linked by email: an administrator links it) |
| `domain_not_allowed` | email domain not in `allowed-domains` |
| `email_not_verified` | no linked user yet and the ID token does not carry `email_verified: true` |
| `expired` | the sign-in took longer than 10 minutes |
| `user_limit` | auto-provision would create a user above `jllm.auth.oidc.max-users` (audit `auth.provision.refused`); existing users still sign in |
| `disabled` | the user was disabled by an administrator ([fast response tools](open-test-recipes.md#fast-response-tools)) |
| `no_role` | role mapping on, `on-no-match=refuse`, no group matched ([role mapping](idp-role-mapping.md)) |

**Break-glass admin.** With mode `both` keep a local admin with a real password that is not linked to the IdP, so an IdP
outage does not lock you out. With mode `oidc` password sign-in is off: recover by restarting with `both`.

### SAML through a broker

jllm has no SAML code. A SAML-only IdP is reached through an identity broker that speaks SAML to the IdP and OIDC to
jllm. Keycloak is the one the compose example ships (profile `keycloak`, [Deployment](deployment.md#container-image-and-compose));
another OIDC broker that can map the SAML attributes to claims works the same way (Dex with its SAML connector is one;
only Keycloak is described step by step here, and the jllm side below is verified against the code, the Keycloak menu names are not).

1. In the broker realm add the SAML IdP (import its metadata). Give the broker the IdP's attributes: map the SAML
   email, display name and group attributes to user attributes, and **trust the email** (Keycloak: the IdP's *Trust Email*
   option, or a mapper that sets `emailVerified`). Without a verified email jllm refuses a first sign-in with `email_not_verified`.
2. Create a confidential OIDC client `jllm` in the realm. Valid redirect URI exactly `<jllm.web.public-url>/auth/oidc/callback`.
3. Make the ID token carry `email`, `name` and, for role mapping, the groups (client mappers: *User Attribute* or *Group
   Membership*, **Add to ID token** on; claim name `groups`). jllm reads the ID token only, never the userinfo endpoint.
4. In jllm:

   ```properties
   jllm.web.public-url=https://jllm.example.com
   jllm.auth.mode=oidc                      # or both, keeping a break-glass admin
   jllm.auth.oidc.issuer=https://idp.example.com/realms/corp
   jllm.auth.oidc.client-id=jllm
   jllm.auth.oidc.client-secret=env:JLLM_OIDC_SECRET
   jllm.auth.oidc.allowed-domains=example.com
   jllm.auth.oidc.auto-provision=true
   jllm.auth.oidc.default-role=guest
   ```

5. Optional: turn on [role mapping](idp-role-mapping.md) and set `jllm.auth.oidc.role-mapping.max-age`.

Limit: the role is evaluated at sign-in only. A user removed from a group at the SAML IdP keeps the role until the next
sign-in; `role-mapping.max-age` forces a new sign-in after that time. There is no SCIM and no logout propagation.

## 3. Identity to user to role

For each OIDC sign-in, in this order (`OidcApi.resolve`):

1. A user already linked to `issuer#subject` is the user. Nothing else is checked.
2. Otherwise the email must be present and verified, else `unknown_user` / `email_not_verified`.
3. If `allowed-domains` is set, the domain must be in it, else `domain_not_allowed`.
4. If exactly one existing, not yet linked user has that email, it is linked to the identity (not if that user is an
   admin or has an `unattended` role: `unknown_user`). More than one match is `unknown_user`.
5. Otherwise, with `auto-provision=true`, a user is created (login id from the email's local part, lower-case,
   `[a-z0-9_-]`, made unique) with the role from the mapping if it matched, else `default-role`. Without
   auto-provision: `unknown_user`. With `max-users` set (> 0) and that many users already (all roles, admins included) the
   user is not created: `user_limit`. With `expires-after-days` set (> 0) the new user gets that expiry (audit `user.expiry`),
   and the expiry sweep removes them with all their data when it passes.

Role mapping (off by default): with it off the IdP never changes a role; with it on the groups in the ID token pick the
role at each OIDC sign-in, never the admin role unless `allow-admin`, never demoting the last admin; a password sign-in
never maps. Each change is raised as `ROLE_CHANGED`. Details: [IdP role mapping](idp-role-mapping.md).

Email at the IdP changes after linking: the link is by `issuer#subject`, so the user stays the same. A deleted or expired user ends their
sessions and data ([deletion](governance-and-audit.md#audit-store)). A role change applies to the next call.

## 4. Authorization

What a tool call needs, from the code (`Role`, `Gate`):

- The role's `tools` patterns (`*` any run of characters; `["*"]` all) decide which tools exist for the user. `admin`
  always has every tool; only its approval, `toolPermissions` and settings can change. `readOnly` limits the role to
  `READ_ONLY` tools.
- `toolPermissions` per pattern: `allow` (runs, no question), `ask`, `deny`. `deny` wins over `ask` over `allow`; then
  the role's `approval` applies:

| `approval` | Meaning |
|---|---|
| `ask` (default) | the harness policy: non-read-only tools ask outside `auto` |
| `always` | like `ask`, and no mode (`auto`, `edit`) waives a question |
| `whitelist` | tools in `tools` run without a question; everything else is unavailable; hooks, `deny` rules and untrusted output still win. `unattended: true` (only with `whitelist`) denies what would still ask |
| `off` | no approval prompts. Do not use on `admin` or on a role with `bash`, write or web tools |

- Global `permissions.deny` rules apply in every mode and a chat grant cannot override them
  ([Security model](security-model.md#1-tool-control)); the user's `disabledTools` and the flow limit only narrow.
- Role setting `allowed-modes` limits the modes the role's users may select.
- Narrowing, never widening: a user cannot add a tool, skill or mode the role does not give.
- Chats belong to their creator (others get 404, as if absent); admins see all chats. `/api/admin/**` answers 403 to non-admins.

## 5. Whose credential is used

| Call | Credential | Cost owner |
|---|---|---|
| Model call | the global provider key; or the user's own key or OAuth login per provider ([provider auth](../guides/provider-auth.md)); or the user's LiteLLM virtual key ([LiteLLM](../guides/litellm.md)) | the key's owner. A run with no user, or whose owner was deleted, gets the connect error, never the global key unless the provider has `allowGlobalFallback` |
| MCP and REST tools | a static header (shared), a per-user `env:` header, or per-user OAuth | the remote service |
| Java tools | whatever your code does; the chat's principal is available | your code |
| Flows | a global flow runs as the user who starts it | that user |
| Sandbox process | no jllm credentials: `JLLM_*` variables are stripped from commands | n/a |

## Known gaps

- Role evaluated at sign-in only; no SCIM; no back-channel logout; one OIDC identity provider.
- Rate limits are in memory per node with `jllm.cluster=memory`, shared in Redis with `jllm.cluster=redis` (let through while Redis is down); model spend and tokens are enforced by LiteLLM, not by jllm (`cost-budget` is an estimate).
- Prompt injection is not solved ([Security model](security-model.md)).
- This page does not yet contain: a precedence table backed by tests, executable scenarios (user removed from an IdP
  group mid-session, budget exhausted in an unattended flow, ...), a scan that fails when a documented key is not in the
  code. Treat the statements above as read from the code, not as test-backed.

Pilot checklist: [Pilot admin guide](pilot-admin-guide.md).
