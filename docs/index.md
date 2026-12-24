# JLLM documentation

**Just downloaded it? Start here: [Quickstart](getting-started/quickstart.md).** From the release zip or from source,
Linux, macOS or Windows, to a first tool call with no API key.

Then pick the path that matches your role.

## Evaluating

| Page | Answers |
|---|---|
| [Why JLLM](why-jllm.md) | what it is for, and when not to choose it |
| [JVM landscape](comparisons/jvm-landscape.md) | how it relates to Spring AI, LangChain4j, ADK, Koog, local engines |
| [Harness comparison](comparisons/harnesses-compare.md), [sources](comparisons/harnesses-sources.md) | feature matrix against terminal agents, with the source of each cell |
| [Security model](enterprise/security-model.md) | threats, controls, what is not covered |
| [Threat model and acceptance](enterprise/threat-model-and-acceptance.md) | Docker sandbox threats, acceptance checklist, incident outline |
| [Compliance and licensing](enterprise/compliance-and-licensing.md) | Apache-2.0, dependencies, data handling |
| [Roadmap and limits](enterprise/roadmap-and-limits.md) | known gaps and future work |
| [Pilot template](enterprise/pilot_template.md) | what to agree, install and check for an enterprise pilot, with checklists |

## Integrating

| Page | Answers |
|---|---|
| [Embed in Java](getting-started/embed-in-java.md) | build a harness, run a chat, add tools |
| [Spring Boot](getting-started/spring-boot.md) | web API auto-configuration and harness beans (recipes) |
| [Quickstart](getting-started/quickstart.md) | from download to a first tool call, on every OS |
| [Try the CLI and web app](getting-started/cli-and-web.md) | the two front ends |
| [Guided setup](getting-started/setup-wizard.md) | jllm-setup, needed for a real setup: a local browser wizard that writes the store, sign-in mode, providers, plugins, image catalog, roles and users, reviews every weakened setting, then composes the start command |
| [Tools](guides/tools.md), [MCP and REST](guides/mcp.md), [Skills](guides/skills.md) | what the agent can use |
| [Provider authentication](guides/provider-auth.md) | a global key, or each user's own key or OAuth login, per LLM provider |
| [LiteLLM](guides/litellm.md) | one proxy key per user, with budget and rate limits chosen by role |
| [Fake provider](guides/fake-provider.md) | offline model for demos and tests: echo, tool calls, canned replies |
| [JavaScript sandbox](guides/js.md) | scripting with no host access of its own; reaches the world only through the role's tools |
| [Flows](guides/workflow.md) | deterministic business processes |
| [How to create a plugin](guides/plugins.md) | a plugin step by step: tools, commands, settings, user connections, endpoints, a page |
| [Extending](guides/extending.md) | custom tools, hooks, plugins, policies, model providers, stores |

## Operating

| Page | Answers |
|---|---|
| [Deployment](enterprise/deployment.md) | shapes, hardening checklist, state and scaling |
| [Backup and restore](enterprise/backup-and-restore.md) | what a backup holds, restore with dry run, maintenance mode, the manual restore exercise |
| [Disaster recovery](enterprise/disaster-recovery.md) | the whole site lost: off-site material, recovery from the database dump or the jllm archive, the drill |
| [Securing a deployment](enterprise/securing-and-enterprise-setup.md) | hardening and enterprise setup, with a final checklist |
| [Hardened configuration](enterprise/hardened-config.md) | the strictest settings in one place; shipped defaults favour a quick start |
| [Authentication and authorization](enterprise/authn-and-authz.md) | how sign-in, role, approval and credentials fit together; SAML through a broker |
| [Identity and access](enterprise/identity-and-access.md) | sign-in, roles, whose credentials a call uses |
| [Pilot admin guide](enterprise/pilot-admin-guide.md) | one page from install to the first user, with links |
| [Alerting](enterprise/alerting.md) | which metric, log line or audit event to alert on, and the gaps |
| [Release notes](../RELEASE-NOTES.md) | breaking changes per release (placeholder until releases are used; see git history) |
| [Docker API credentials](enterprise/docker-api-least-privilege.md) | least privilege for the Docker hosts that run sandboxes |
| [Open test recipes](enterprise/open-test-recipes.md) | trial role: OIDC-only entry, tool set, sandbox for strangers |
| [Per-role limits](enterprise/role-limits.md) | rate limits per user, model limits (LiteLLM) and cost budget per role |
| [IdP role mapping](enterprise/idp-role-mapping.md) | roles from identity provider groups at sign-in (off by default) |
| [Governance and audit](enterprise/governance-and-audit.md) | approvals, hooks, events, ports, the audit store (jllm-audit plugin: file or SQL, hash chained, retention, admin export) |
| [Observability](enterprise/observability.md) | metrics, tracing, cost (Micrometer and OTel recipes) |
| [Sandboxes](guides/sandbox.md) | local, Docker, daemon, remote |
| [Configurations](guides/configurations.md) | unsafe, webSafe, cliSafe: what each one allows |

## Reference and contributing

[USAGE](reference/usage.md) · [SETTINGS HIERARCHY](reference/settings-hierarchy.md) · [INTERNALS](reference/internals.md) · [CACHES](reference/caches.md) ·
[FLOW](reference/flow.md) · [HISTORY](reference/history.md) · [PUBLISHING](reference/publishing.md)

Module READMEs: [jllm-harness](../libs/core/jllm-harness/README.md) · [jllm-cli](../jllm-cli/README.md) ·
[jllm-web-commons](../libs/web/jllm-web-commons/README.md) · [jllm-web-spring-starter](../libs/frameworks/jllm-web-spring-starter/README.md) · [jllm-web-backup](../libs/web/jllm-web-backup/README.md) · [jllm-sql-spring-starter](../libs/frameworks/jllm-sql-spring-starter/README.md) · [jllm-web](../jllm-web/README.md)
