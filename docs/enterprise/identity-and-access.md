# Identity and access

> **Terms.** An *identity provider* is the OIDC sign-in service (`jllm.auth.oidc.*`, one in the web app). A *model provider* is an LLM endpoint from the `providers` settings. Each mention below says which one it means.

Who may use the agent, which tools they get, and whose credentials a tool call carries. How the pieces fit together, in order: [Authentication and authorization](authn-and-authz.md). The library knows nothing
about sign-in; the web layer asks three small interfaces, so you can plug in your own identity system.

## Three interfaces

Defined in [jllm-web-commons](../../libs/web/jllm-web-commons/README.md), mounted by [jllm-web-spring-starter](../../libs/frameworks/jllm-web-spring-starter/README.md). Each has a deny-by-default fallback, so a missing
implementation locks the application instead of opening it.

| Interface | Question it answers | Fallback |
|---|---|---|
| `WebAuthentication` | who sent this request (`Principal`: `id()`, `admin()`) and which `/api` paths are open | nobody; 401 |
| `ChatAccess` | may this user see this chat (`canSee`), and which chats a listing may load (`visibility`, applied by the store; default: everything) | none; 404 |
| `HarnessIdentity` | the user's credentials, tool policy and principal; where OAuth tokens are kept | no credentials, no tools |

A chat a user may not see answers 404, as if it did not exist.

## The web application (`jllm-web`)

![Role editor in jllm-web](../images/roles_web.png)

- **Password** sign-in with a sliding session cookie; the user's other sessions are revoked on a password change;
  3 failed sign-ins lock a login (for that address) for 30 minutes, 100 attempts in 10 minutes lock an address for 10 minutes, and an unknown login and a wrong password give the same answer.
- **OpenID Connect**: authorization code with PKCE against one identity provider (Entra, Keycloak, Okta, Google, ...). Optional
  `allowed-domains`, linking by verified email, optional auto-provisioning with a default role. Modes
  `password`, `oidc` or `both`. Setup: [jllm-web](../../jllm-web/README.md#sign-in-with-openid-connect).
- **Role mapping** (off by default): the groups of the ID token pick the role at each sign-in, through an `idp` setting
  on each role (groups, priority); never the admin role unless allowed, never the last admin demoted; a password sign-in never changes the role. A broker
  (Keycloak) in front of a SAML identity provider works the same way. See [IdP role mapping](idp-role-mapping.md).
- **Roles** are files listing tool patterns (`read_file`, `mcp__docs__*`, `billing__*`), an optional `readOnly` flag,
  an `approval` setting (`ask`, `always`, `off` or `whitelist`; any other value is refused), an `unattended` flag (only with `whitelist`, with no question-asking tool granted; the `admin` role can be neither), optional per-tool `toolPermissions` (allow, ask, deny) and settings, free JSON per feature, among them a `sandbox` (`none` by default, `shared-local`, `docker-isolated`, `docker-open`: where the role's users get files and a shell, see [Sandboxes](../guides/sandbox.md#the-web-a-sandbox-per-role)). One role per user, which must exist (SQL: foreign key `users.role` -> `roles`; files: checked in code). A role held by users cannot be deleted (409 naming them). `admin` always has every tool: only its approval, tool permissions and settings can change, and it cannot be removed.
- **Narrowing, never widening**: a user can switch off tools and skills their role allows, but cannot add any.
- **Own skills** per user, bounded in size and count.
- **Tools per flow**: besides the global switches above, a user can switch tools off for their runs of one flow or catalogue task (kept in the user profile in the file or the SQL store: `flowTools`, column `flow_tools`; keyed `personal/<flow>` or `global/<flow>`; at most 500 flows, 200 patterns each of 200 characters). It narrows only, is written by the user for themselves through the flow endpoints (`PUT /api/plugins/jllm-workflow-web/flows/{scope}/{name}/tools`), is read-only for administrators in the user list, and goes when the flow is deleted. The administrator's own limit of a flow, `allowedTools`, is part of the flow definition and only an administrator can write it; see [workflows](../guides/workflow.md#tool-limit-of-a-flow). A run of a flow may use the role's tools that the limit lets through, minus the user's switches.
- **Run limits** (sub-agent and `task` call timeouts, extra turns on request) are global settings, and an administrator can override each for one user (a field left empty uses the global value). These `UserLimits` are not the per-role model limits of LiteLLM (`litellm` role setting, [per-role limits](role-limits.md)). Only the administration endpoints write them (`PUT /api/admin/users/{id}/limits`); the user's own profile endpoints cannot, so a user cannot raise their own limits. Values are validated against the same ranges as the global ones (timeouts 1 to 86400 s, extensions 1 to 100, turns per extension 1 to 1000). A run uses the owner's override, else the global value read at that moment (no restart).

## Whose rights a tool call uses

| Source | Credential |
|---|---|
| Your Java tools | whatever your code does; the tool context gives the chat id, from which the chat's principal is looked up (see [Spring Boot](../getting-started/spring-boot.md#your-services-as-tools)) |
| MCP servers, REST APIs | a static header (shared), a per-user `env:` header, or OAuth per user. A per-user OAuth call carries that user's token |
| Flows | a global flow runs as the user who starts it; roles can restrict Java actions, checked when the flow is saved |

## Not there yet

- The web app takes one OIDC identity provider (`jllm.auth.oidc.*`); a second one needs a broker in front. Group to role mapping is evaluated at sign-in only: a group removed at the identity provider applies at
  the next sign-in (bound it with `role-mapping.max-age`); no SCIM, no back-channel logout ([limits](roadmap-and-limits.md)).
- Model credentials are a global key, or each user's own key or OAuth login, per model provider: [Provider authentication](../guides/provider-auth.md). With a LiteLLM proxy the server makes one virtual key per user, with the limits of the role: [LiteLLM](../guides/litellm.md), [per-role limits](role-limits.md). A run with no user, or whose owner was deleted, gets the connect error, never the global key (unless the provider has `allowGlobalFallback`).
- No native SAML and no SCIM. Put an OIDC broker (Keycloak or similar) in front of a SAML identity provider, with the email marked verified; its groups reach the
  [role mapping](idp-role-mapping.md) when the broker puts them in the ID token. Setup: [Authentication and authorization](authn-and-authz.md#saml-through-a-broker).
- Users, roles, skills and sessions are stored in SQL (`jllm-sql-spring-starter`: SQLite, MySQL, PostgreSQL), as files
  (`jllm.store=file`) or in memory (sessions in file mode). The repository interfaces are in `jllm-harness`, so another
  implementation does not touch the controllers or the harness ([SQL starter](../../libs/frameworks/jllm-sql-spring-starter/README.md)).

If you embed the harness in an application with its own users, skip `jllm-web` and pass your own principal to
`AgentHarness`; see [Embedding](../getting-started/embed-in-java.md) and
[Spring Boot](../getting-started/spring-boot.md).

Step-by-step hardening and enterprise setup: [Securing a jllm-web deployment](securing-and-enterprise-setup.md).
