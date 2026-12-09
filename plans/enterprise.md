# Enterprise pilot and open test: open items

NO RETROCOMPATIBILITY

## Goal

What still stands between the current code and (A) an enterprise pilot, and (B) an open (public) test. Finished items
(E1-E7, E9-E13, E19, E21, E22, E25, E27, E30, E31 and designs D1-D5) are in the done log of `TODO.md`, the docs under
`docs/enterprise/` describe them. Items tracked elsewhere keep their ID.

- **Enterprise pilot**: one organization, 10-50 known users through its IdP (OIDC, or SAML via a broker), one web node,
  SQL store, Docker sandbox, real but limited-sensitivity data, a few weeks, a named admin on the customer side.
- **Open test**: a public instance, users not known in advance, untrusted input, our model keys and our Docker hosts,
  no sensitive data allowed.

Still missing: CI green and branch protection on the tagged commit (owner), the pilot's real model and proxy,
authenticated ZAP scan and external pen test, PostgreSQL/MySQL restore and multi-node tests, real-IdP login check,
alerting gaps (per-status model error metric, metrics module in the web jar), legal text and review, operator work on the
Docker hosts.

**Decided**
- No invite codes, no waitlist, no captcha, in the pilot or the open test.
- Rate limits: default 0 (no limit) everywhere; set per role; counters per user, per node, in memory.
- Backup/restore: no porting between store kinds; own module `web/jllm-web-backup`.

## A. Enterprise pilot

### A1. Blockers

- [~] E8 Release evidence: H6.1 (full `mvn test`, coverage, CI green, branch protection) on the tagged pilot commit;
  OWASP scan with no CVSS >= 7 (criteria 1 and 2).
  Run here 2026-12-04 on an uncommitted copy of the working tree: full `mvn test` green (3118 tests, 21 skipped; the
  container-based PostgreSQL/MySQL ITs are not in `mvn test`), OWASP 0 vulnerabilities (NVD data of 2026-12-03, .NET
  analyzer not run), coverage lines 88.2%, branches 75.9% (`docs/coverage/README.md`). Open, owner task: CI green on the
  tagged commit and branch protection; rerun all of the above on the tagged commit (also redo the line-by-line diff review of the git history/tag diff there;
  `RELEASE-NOTES.md` is a placeholder, no release notes yet, history is in git).

### A2. Should (pilot can start, done during it)

- [ ] E14 H6.2 TLS tests against a real remote Docker host, only if the pilot uses remote hosts.
- [~] E15 H6.6 least privilege for the Docker API credentials (dedicated host for sandboxes, no other workloads).
  Recipe done: [docs](../docs/enterprise/docker-api-least-privilege.md). Operator work on the pilot's hosts and H6.6 stay open.
- [~] E16 Alerting recipe ([docs](../docs/enterprise/alerting.md)). Open: per-status model error metrics; the `jllm-web`
  jar has no metrics module (add `jllm-micrometer`).

### A3. Accepted in writing for the pilot (not done)

Single node (no multi-instance failure test), no external pen test (an internal review plus the threat model instead),
no DR exercise beyond the restore exercise, no SCIM, role evaluated at sign-in only, prompt injection not solved,
text-only model input, LiteLLM integration verified only against a fake upstream, not a real provider.
These go in the pilot agreement, with the acceptance criteria table of `threat-model-and-acceptance.md` filled.

### A4. Non-code

**Decided:** the pilot is run from `docs/enterprise/pilot_template.md` (one copy per pilot, with its checklists);
E17-E19 fill it, A3 is its section 6.

- [ ] E17 Pilot agreement: scope, allowed data classes, model provider and its data terms (DPA, region, retention),
  success criteria, duration, exit (data returned through the user export and deleted, evidence from the audit store).
- [ ] E18 Support: contact, response times during the pilot, how bugs are reported, incident owners (section 4 of the
  threat model with names).

## B. Open test (in addition to A1)

### B1. Blockers

- [~] E20 Entry: OIDC only, `auto-provision` into a `trial` role, verified emails only, user cap. Recipe and code done
  ([docs](../docs/enterprise/open-test-recipes.md)). Open: no admin API to set `externalId` (an admin in `oidc` mode
  needs a store edit or role mapping).
- [~] E23 Sandbox for strangers: hardened profile, `none` network (or egress through an allowlisting proxy), dedicated
  Docker hosts cut from internal networks and the cloud metadata address, rootless, gVisor through
  `sandbox.docker.runtime` tested (H6.7), H6.6 done. The web node holds no credentials for anything internal.
  Checklist written ([docs](../docs/enterprise/open-test-recipes.md#sandbox-for-strangers-checklist)); gVisor testing and
  the operator work are open.
- [~] E24 Tool set of the `trial` role: no MCP/REST sources that reach internal systems, `web_fetch` with
  `blockLocalHost` and extra blocked ranges, no host work dirs.
  Recipe done ([docs](../docs/enterprise/open-test-recipes.md#tool-set-of-the-trial-role)); the role itself is not created
  by any shipped default.
- [~] E26 Legal pages in the UI. Mechanism done (`jllm.web.legal.*`, accept screen, audit `legal.accept`, placeholder
  templates under [docs/legal-templates](../docs/legal-templates/README.md)). Open: the actual text, its legal review,
  cookie consent decision, checking the privacy statements against the deployment.
- [ ] E28 External test before opening: an external pen test of auth, chat API, uploads and the sandbox (H6.14);
  findings fixed or accepted. The automated ZAP baseline is done (0 FAIL, 6 WARN); the authenticated scan is open.

### B2. Should

- [ ] E29 Monitoring dashboard and alerts (E16) with spend and abuse signals; status page fed by the health endpoints.
- [ ] E32 Load test: no per-node capacity figure and no sandbox creation rate yet (the minimal script
  `scripts/test/load_test.py` ran 8 users x 2 runs and 30 SSE connections through Caddy without errors).

## Order

1. E8: owner tasks on the tagged commit. Pilot can start once finished.
2. A4: E17, E18 (non-code owner tasks). A2 during the pilot: E14, E15, E16.
3. Open test: finish the `[~]` items E20, E23, E24, E26; E28 (external pen test and authenticated scan, to run last on
   the final build); E29, E32.
