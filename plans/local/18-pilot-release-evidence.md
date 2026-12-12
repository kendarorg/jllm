# Enterprise pilot: release evidence and non-code items

- [ ] Owner: CI green on the tagged commit, branch protection and required checks on `main`, signed commits (also tracked in #19).
- [ ] Rerun full `mvn test` with coverage and OWASP (no CVSS >= 7) on the tagged commit; redo the line-by-line diff review of the tag diff. Last run 2026-12-04: 3118 tests, lines 88.2%, branches 75.9%.
- [ ] Check whether `PermissionRulesPathTest.symlinkIntoDeniedDirIsResolved` also fails on `main` (WSL `/mnt/c`).
- [ ] Release notes (`RELEASE-NOTES.md` is a placeholder).
- [ ] Pilot agreement from `docs/enterprise/pilot_template.md`: scope, data classes, model provider terms (DPA, region, retention), success criteria, duration, exit.
- [ ] Support: contact, response times, bug reporting, named incident owners.
- [ ] Fill the acceptance criteria table; list accepted limits (one node, or several with the two-node test run on the release build and Redis HA decided; no external pen test, no SCIM, role at sign-in, prompt injection unsolved, text-only input).

## Definitions and decisions

- Enterprise pilot: one organization, 10-50 known users through its IdP (OIDC, or SAML via a broker), one web node, SQL store, Docker sandbox, real but limited-sensitivity data, a few weeks, a named admin on the customer side.
- Decided: the pilot is run from `docs/enterprise/pilot_template.md` (one copy per pilot, with its checklists); the agreement and support items fill it; accepted limits are its section 6.
- Decided: no invite codes, no waitlist, no captcha. Rate limits default 0 (no limit), set per role; counters per user, in memory per node with `jllm.cluster=memory`, shared in Redis with `jllm.cluster=redis`.
- Pilot should-haves, done during the pilot: TLS tests on a real remote Docker host (only if remote hosts are used), least privilege for the Docker API credentials (operator work), alerting recipe.
- Order: release evidence on the tagged commit first (pilot can start after), then the non-code items.
