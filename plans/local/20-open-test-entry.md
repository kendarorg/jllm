# Open (public) test: entry requirements

Public instance, unknown users, our keys and Docker hosts, no sensitive data. Related: #18, #19.

- [ ] Admin API to set `externalId` (an admin in `oidc` mode needs a store edit or role mapping today).
- [ ] Ship a `trial` role default with the restricted tool set (no internal MCP/REST sources, `web_fetch` with `blockLocalHost`, no host work dirs).
- [ ] Sandbox for strangers: operator work on hosts and gVisor test (see the Docker issue).
- [ ] Legal pages: actual text, legal review, cookie consent decision, privacy statements checked against the deployment.
- [ ] Authenticated ZAP scan (baseline done: 0 FAIL, 6 WARN).
- [ ] External pen test of auth, chat API, uploads and the sandbox; findings fixed or accepted. Also DR exercise, multi-instance failure test, incident response procedure.

Decided: no invite codes, waitlist or captcha.

## Context

Open test: a public instance, users not known in advance, untrusted input, our model keys and our Docker hosts, no
sensitive data allowed. Entry recipe: OIDC only, `auto-provision` into a `trial` role, verified emails only, user cap
(`docs/enterprise/open-test-recipes.md`). Legal mechanism exists (`jllm.web.legal.*`, accept screen, audit `legal.accept`,
templates under `docs/legal-templates`). Order: finish entry, sandbox, tool set and legal items; run the external test
last, on the final build.
