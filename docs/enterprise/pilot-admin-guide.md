# Pilot admin guide

One page, in order, from install to the first user. It adds no settings of its own: each step names the page that has
them. The agreements, checklists and acceptance table are in the [pilot template](pilot_template.md); this guide is what
the named administrator on the customer side follows. Pilot users report problems with the
[pilot feedback issue form](../../.github/ISSUE_TEMPLATE/pilot-feedback.yml) (or the channel agreed in section 7 of the template).

## 0. Before you start

- Read [Security model](security-model.md) and the [threat model](threat-model-and-acceptance.md); the accepted limits are
  section 6 of the pilot template (one node unless the pilot runs several with `jllm.cluster=redis` and the [multi-node test](open-test-recipes.md#multi-node-test) was run on its build; role evaluated at sign-in only, no SCIM, prompt injection not solved).
- Decide: the identity provider (OIDC, or SAML through a broker), the model provider and its data terms, whether Docker
  sandboxes are used, whether LiteLLM enforces spend.

## 1. Install

Use the container image and the compose example (`jllm-web` + PostgreSQL + TLS proxy): [Deployment](deployment.md#container-image-and-compose).
Set `JLLM_TOKEN_KEY` and the database password, the public host name and `jllm.web.public-url`. The image has no Docker CLI,
so Docker sandboxes need a derived image or the jar. Check `https://<host>/api/health/ready` answers 200 over TLS (503
until a default model provider is chosen, step 4). Settings reference: [Securing a deployment](securing-and-enterprise-setup.md),
[Hardened configuration](hardened-config.md).

The model providers, roles and users of steps 2 to 6 can be prepared before the first start with the
[guided setup](../getting-started/setup-wizard.md), at its Hardened level: it applies them to the SQL store by JDBC
URL, or exports a SQL script for an empty PostgreSQL database, and its review lists every setting weaker than the
level. The administration screens named below then serve for the changes during the pilot.

## 2. Sign-in and the first admin

- The first admin password is logged once at start (`jllm.web.use-real-password=true`); change it, then protect the log.
- Set up the identity provider: [Authentication and authorization](authn-and-authz.md) (OIDC keys, SAML through a Keycloak
  broker, `allowed-domains`, `auto-provision`, `default-role`). Keep a local break-glass admin that is not linked to the IdP.
- Optional: [IdP role mapping](idp-role-mapping.md): groups to roles, with `max-age` so removed groups take effect.

## 3. Roles, tools and approvals

Create the roles of the pilot (Administration, Roles): tools, `approval` (never `off`), `toolPermissions`, sandbox kind
per role. Shipped roles and the semantics: [Securing a deployment, roles and permissions](securing-and-enterprise-setup.md#roles-and-permissions). Web access
guard and `permissions.deny`: [Securing, tool safety](securing-and-enterprise-setup.md#5-tool-safety).

## 4. Model provider and keys

Administration, Providers: add the provider, choose the default. Keys: one shared key, each user's own key, or LiteLLM
per-user keys: [Provider authentication](../guides/provider-auth.md), [LiteLLM](../guides/litellm.md). Prices make the cost
estimate work: [Observability, cost control](observability.md#cost-control).

## 5. Limits and budgets

Per role: request, run, tool-call, sandbox-time, upload and chat limits, model limits (LiteLLM) and cost budget:
[Per-role limits](role-limits.md). Defaults are no limit; set them before users arrive.

## 6. Sandbox (only if roles use Docker)

Role sandbox kind, images, Docker hosts, clean-up: [Sandboxes](../guides/sandbox.md). Hardened profile and `none` network
for untrusted roles; a dedicated Docker host with least privilege: [Docker API credentials](docker-api-least-privilege.md).

## 7. Audit, backup and alerts

- Audit store on, retention chosen, export path agreed: [Governance and audit](governance-and-audit.md#audit-store).
- Scheduled backup and the manual restore exercise (acceptance criterion 11): [Backup and restore](backup-and-restore.md).
- Alerts and their gaps: [Alerting](alerting.md). Metrics and tracing: [Observability](observability.md).

## 8. First user

1. Create or let the IdP provision the user; check the role in the Users tab and the audit record `auth.signin`.
2. Have the user sign in, start a chat, run one tool that asks for approval, and one that is denied.
3. Check that a limit works (lower one temporarily, expect `429`) and that the user sees it.
4. Take a backup, then note the date in the pilot record.

## 9. During and after

Upgrades: [Upgrades](deployment.md#upgrades) and the [release notes](../../RELEASE-NOTES.md). Incidents:
[threat model, incident outline](threat-model-and-acceptance.md). End of the pilot: export and delete user data
([Governance](governance-and-audit.md#audit-store)), evidence from the audit store.
