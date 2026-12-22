# RBAC

## Why

Roles exist (`Role`: tools, `readOnly`, `approval`, `toolPermissions`, free `settings`), and the IdP group-to-role
mapping picks one at sign-in. The model is flat and coarse: one role per user, no scoped administration, no
per-resource rules. This issue defines what "RBAC" must add before an organization with several teams can use it.

## Gaps today

- One role per user; no composition (a team role plus a project role).
- `admin` is all-or-nothing: no delegated admin for users, providers, backup or audit separately.
- Role is evaluated at sign-in only (bounded by `role-mapping.max-age`); a group change at the IdP applies at next sign-in.
- No per-resource scoping: workspaces, flows, skills, MCP sources and providers are not granted per role or per team.
- No per-user tool-call quotas.
- Chat visibility is owner plus admins only; no team sharing.

## Proposal

- [ ] Permission model: list the actions (admin areas, provider use, MCP/REST source use, flow run/edit, workspace access, audit read) as named permissions; roles become sets of them.
- [ ] Delegated admin: split `admin` into `users`, `providers`, `settings`, `backup`, `audit`; keep `admin` as the union; last-admin guard stays.
- [ ] Multiple roles per user, merge rule "narrowing, never widening" for deny and approval, union for grants; document precedence.
- [ ] Teams (groups) as a first-class object, mapped from IdP groups; resources (workspaces, flows, sources) granted to teams.
- [ ] Re-evaluate role on session refresh, not only at sign-in.
- [ ] Admin UI and API through `Gate`; every change audited with the hash-chained audit store.
- [ ] Tests: precedence matrix, role change mid-chat/run, deleted owner, last-admin guard.
- [ ] Docs in the authn/authz page.

## Not in scope

SCIM, SLO, per-provider price-based quotas.

## Done when

An admin can grant a team access to a workspace and a source, delegate user management without full admin, and a
precedence test table documents every combination.
