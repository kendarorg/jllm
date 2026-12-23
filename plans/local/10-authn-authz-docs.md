# Authentication and authorization documentation (remaining)

Page `docs/enterprise/authn-and-authz.md`: sections 1-5, 10 and the SAML broker part are written. Every statement must
be checked against code; bugs found are fixed in code first.

- [ ] Inventory of decision points and precedence tests (generated precedence table: role allow + global deny, role deny + per-chat grant, `auto` + classifier, `approval: off` + `ask` rule, read-only role + write tool, narrowed tool).
- [ ] Section 6 (LiteLLM: summarise and link) and section 7 (role settings, provider management, backup/restore).
- [ ] Section 8 scenarios, each backed by a small test with fake IdP and fake LiteLLM proxy; section 9 troubleshooting; section 11 pilot checklist.
- [ ] Test scanning the page for `jllm.*` keys and role/setting names; fails on keys missing in code.
- [ ] Review by someone who did not write the code, completing the Keycloak (OIDC and SAML broker) setup from the page alone.
- [ ] Trim `identity-and-access.md`, `securing-and-enterprise-setup.md`, `roadmap-and-limits.md`; update `docs/index.md` and `security-model.md`.

## Goal and decisions

One canonical page, `docs/enterprise/authn-and-authz.md`, for the pilot administrator: who is the user, what a role
grants, what mode/approval then changes, which setting wins, what is out of reach. Other pages link to it instead of
repeating it. English, short, tables, mermaid for sequences, no marketing. Docs site only (not in the web UI). Split
into several pages only if it exceeds about 400 lines (hard limit about 1k). Risks: doc drift (executable scenarios,
key-scan test), documenting a bug (found in the inventory), overlong page.

## Outline of the open sections

- 6. Model cost and rate limits: link `docs/guides/litellm.md` and `docs/enterprise/role-limits.md`, do not repeat. Cover `role.settings.litellm` (`LiteLlmLimits`, not `UserLimits`), key lifecycle (sign-in, role change, role save, user delete), budget error vs RPM/TPM 429, runs with no user or a deleted owner get the connect error (never the global key unless `allowGlobalFallback`), gap for tool activity.
- 7. Administration: admin-only role/provider/settings APIs via `Gate`; maintenance mode; backup/restore contents and who may run them.
- 8. Worked scenarios, each ending with a table (authn result, role, effective tools, approvals, model limits, cost owner): SAML guest via Keycloak broker (role from mapped group) asks for `bash`; user removed from an IdP group mid-session; Keycloak OIDC `poweru` in `auto` mode with deny on `rm`; admin with `approval: off`; role changed or user deleted mid-chat/run; LiteLLM budget exhausted in an unattended flow; local break-glass admin with IdP down.
- 9. Troubleshooting (symptom, cause, fix): `authError` codes, unknown_user, domain refused, broker redirect URI mismatch behind a proxy, 403 vs 404 on chats, tool missing (role vs chat group vs user switch-off), "connect your account", role not changing at sign-in (claim missing, `no_role`).
- 11. Pilot checklist: ordered, copyable, linking to exact settings.
- Section 10 (known gaps) is the single source replacing the gap lists in `roadmap-and-limits.md`, `identity-and-access.md`, `securing-and-enterprise-setup.md`.

## Method (the page must be true)

- Every statement checked against code, not existing docs; inconsistencies are bugs fixed in code first (tests follow code; change a test only when provably wrong).
- Precedence table generated from a test running combinations.
- Each scenario backed by a small test using existing infrastructure (fake IdP, fake LiteLLM proxy, no real LLM, no Docker); scenario IDs in test names and page.
- Key-scan test for `jllm.*` keys and role/setting names.
- Review by someone who did not write the code.

## Edits to existing docs

Shorten `identity-and-access.md` to interfaces and sample implementation; keep settings in
`securing-and-enterprise-setup.md` section 2 and link its "Known gaps" here; link from `security-model.md` ("Tool
control", "Web application") and update its threat mapping; point the identity row of `roadmap-and-limits.md` here;
link from `jllm-web/README.md` sign-in sections; add to `docs/index.md`; reword "No SAML or SCIM" to the broker
approach and the sign-in-only role limit.

## Code starting points

`libs/web/jllm-web-commons/.../auth/{AuthApi,OidcApi,OidcClient,OidcProperties,LoginThrottle,CookieAuthentication,PasswordHasher}`,
`Gate`, `users/{Permissions,UserCredentialResolver}`, `admin/AdminApi`, `me/MeApi`; `libs/core/jllm-harness`:
`identity/{Role,LoginSessionRepository}`, `agent/ToolSelector`, `auth/OAuthCredentialResolver`; `libs/core/jllm-commons`:
`permission/ToolApprovalPolicy`, `auth/{UserPolicy,UserPolicyResolver,TokenStore}`; LiteLLM: `libs/core/jllm-harness-llm-litellm`.
