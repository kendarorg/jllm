# Pilot template

Copy this page for each pilot and fill it in. Each section ends with a checklist; a box is ticked only with evidence
(link, date, who). A pilot starts when sections 1 to 6 are complete and ends with section 9.

Related pages: [Securing a deployment](securing-and-enterprise-setup.md),
[Hardened configuration](hardened-config.md), [Deployment](deployment.md),
[Threat model and acceptance](threat-model-and-acceptance.md), [Roadmap and limits](roadmap-and-limits.md).

## 1. Pilot summary

| Field | Value |
|---|---|
| Organization | |
| Pilot owner (organization) | |
| Pilot owner (jllm side) | |
| Start date / end date | |
| Number of users (planned, maximum) | |
| Use cases (what the agents will do) | |
| jllm version (release tag and commit) | |
| Environment (host, OS, Docker host, database) | |

- [ ] Use cases written as concrete tasks (for example "review pull requests of repository X", "answer questions
  over the HR policy documents").
- [ ] Number of users and duration agreed.

## 2. Scope and data

| Field | Value |
|---|---|
| Data classes allowed (public, internal, confidential, personal) | |
| Data classes not allowed | |
| Systems the agents may reach (MCP, REST, repositories, hosts) | |
| Systems the agents must not reach | |
| Model provider and model | |
| Provider data terms (DPA, region, retention, training use) | |
| Where data is stored (database, data folder, backups) | |

- [ ] Data classes agreed with the organization's data protection owner.
- [ ] Model provider terms checked: retention, region, no training on the organization's data.
- [ ] A local model is used if data must not leave the network ([Compliance](compliance-and-licensing.md#data-handling)).
- [ ] Every system the agents reach is listed; nothing else is configured as a tool source.

## 3. Success criteria

| Criterion | Measure | Target | Result |
|---|---|---|---|
| Usefulness | tasks completed without rework, per user feedback | | |
| Adoption | active users per week | | |
| Safety | approvals denied, deny rules hit, incidents | 0 incidents | |
| Cost | model spend per user per week | | |
| Operations | unplanned downtime, restore time | | |

- [ ] Criteria and targets agreed before the start.
- [ ] Where each measure comes from is known (metrics, audit records, feedback form).

## 4. Installation checklist

Identity and access
- [ ] Sign-in through the organization's IdP (OIDC, or SAML through a broker); password mode off, break-glass admin
  documented ([Identity and access](identity-and-access.md)).
- [ ] `allowed-domains` set; auto-provision default role is least privilege.
- [ ] IdP group to role mapping decided (on or off) ([IdP role mapping](idp-role-mapping.md)).
- [ ] Roles written down: tools, approval, permissions, sandbox, limits per role.

Exposure
- [ ] TLS proxy in front, SSE unbuffered, `public-url` set ([Securing](securing-and-enterprise-setup.md#1-bind-and-expose)).
- [ ] Health probes of the proxy or orchestrator point at the readiness endpoint ([Deployment](deployment.md)).
- [ ] Request limits per role set, or left at 0 (no limit) by decision.

Storage and secrets
- [ ] SQL store (PostgreSQL or MySQL recommended); credentials from the environment.
- [ ] `JLLM_TOKEN_KEY` set and stored apart from backups.
- [ ] Model keys as `${ENV}` references, or per-user credentials; LiteLLM per-user keys and budgets if spend must be
  capped per user ([LiteLLM](../guides/litellm.md), [Per-role limits](role-limits.md)).

Sandbox
- [ ] Roles that need files or a shell use a Docker sandbox; hardened profile for roles with untrusted input.
- [ ] Docker host dedicated to sandboxes, rootless; remote daemon over TLS, `allowInsecure=false`
  ([Sandbox](../guides/sandbox.md)).
- [ ] Sandbox image pinned by digest and scanned.
- [ ] Network: sandbox network `none`, or egress firewalled; `web.blockLocalHost=true`.

Audit, monitoring, backup
- [ ] Audit store on (file or SQL), retention agreed ([Governance and audit](governance-and-audit.md)).
- [ ] Metrics and alerts wired ([Observability](observability.md)).
- [ ] Backup scheduled (`jllm.backup.schedule`, `keep`, `dir` on its own volume, copied off the host); the manual restore exercise of [Backup and restore](backup-and-restore.md) done on a clean machine and timed (date, who, backup time, restore time, result: ____). Closes acceptance criterion 11.
- [ ] Disaster recovery: off-site material of [Disaster recovery](disaster-recovery.md) in place (archives, database dump, keys and passphrase kept apart); `test/stack/dr_drill.py --report` passed on the release build (report attached); the manual part done (date, who, path, recovery time, RPO and RTO targets: ____). Closes acceptance criterion 12.

Release
- [ ] Release commit: CI green, OWASP scan without findings of CVSS 7 or higher.
- [ ] Hardened configuration applied ([Hardened configuration](hardened-config.md)).

## 5. Acceptance criteria

Fill the table of [Threat model and acceptance](threat-model-and-acceptance.md#3-acceptance-criteria-before-sensitive-workloads)
and attach it here. Criteria left open go to section 6.

- [ ] Acceptance table filled, each row with evidence or moved to section 6.

## 6. Accepted limits

Limits the organization accepts in writing for this pilot. Start from [Roadmap and limits](roadmap-and-limits.md).

| Limit | Accepted by | Date |
|---|---|---|
| One web node, or several with `jllm.cluster=redis`: multi-node test (`test/stack/cluster_nodes.py --report`) run on the build, report attached, Redis high availability decided | | |
| No external penetration test (threat model and internal review instead) | | |
| Prompt injection is not solved; approvals and sandbox limit the damage | | |
| Role from the IdP evaluated at sign-in only; no SCIM | | |
| Text-only model input | | |
| LiteLLM integration not verified against a real proxy before this pilot | | |
| | | |

- [ ] Every open acceptance criterion and every known limit that applies is listed and signed.

## 7. Support and incidents

| Field | Value |
|---|---|
| Support contact (jllm side) | |
| Support hours and response time | |
| How users report problems (form, issue template, channel) | |
| Incident owner (organization) | |
| Incident owner (jllm side) | |
| Security contact for jllm flaws | github@kendar.org ([SECURITY](../../SECURITY.md)), no public issues |

- [ ] Incident response outline of the [threat model](threat-model-and-acceptance.md#4-incident-response-outline)
  adopted with the names above.
- [ ] Users know how to report a problem and how to give feedback.

## 8. During the pilot

| Week | Active users | Spend | Incidents | Feedback summary | Changes made |
|---|---|---|---|---|---|
| 1 | | | | | |
| 2 | | | | | |
| 3 | | | | | |
| 4 | | | | | |

- [ ] Weekly review held; audit records checked for denied approvals and limit hits.
- [ ] Upgrades during the pilot follow the upgrade procedure ([Deployment](deployment.md#upgrades)), with a backup taken before (`pre-upgrade` step).

## 9. End of the pilot

- [ ] Results against section 3 written down.
- [ ] Decision: continue, extend, or stop.
- [ ] If stopping: users' data exported where the organization asks for it, then users deleted (all their data goes;
  audit records and backups follow their retention); evidence from the audit records.
- [ ] Backups and model provider keys of the pilot removed or rotated.
- [ ] Lessons and open issues handed to the jllm maintainers.
