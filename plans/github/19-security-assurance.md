## Why

`SECURITY.md` and the first CI workflows (build, OWASP, SBOM, image scan) exist. What is left is the remaining scanners, the audits and
the publication. Adopters need evidence, not only a security model document.

This issue tracks the path from "self-reviewed" to "independently audited". Fixes stay in #12; test coverage of tool
misuse stays in #18; dependency suppressions in #23.

## P0: Disclosure channel

- [ ] Complete `SECURITY.md`: 7-day response target, advisory and CVE on fix, reporter credit, scope and out-of-scope
      (demo defaults), link to `docs/enterprise/security-model.md`
- [ ] Enable GitHub private vulnerability reporting and link it from `SECURITY.md`
- [ ] Enable Dependabot alerts and security updates, and secret scanning with push protection
- [ ] Publish advisories for the #12 findings that affect released versions once they are fixed

## P1: CI and continuous scanning

- [ ] `ci.yml` already runs `mvn verify`; add the JaCoCo report as an artifact
- [ ] Pin every action by full commit SHA; set `permissions: read-all` and widen per job only when needed
- [ ] CodeQL for Java (`security-extended` query suite)
- [ ] OWASP Dependency-Check failing on CVSS >= 7 (reviewed suppression file exists, see #23)
- [ ] OpenSSF Scorecard action plus badge
- [ ] SonarQube Cloud (free for public repos, SAST only), optional
- [ ] Branch protection on `main`: required checks, no force push
- [ ] Release workflow: publish to Maven Central from CI only, with signed artifacts and SBOM (CycloneDX)

## P2: AI-assisted audit (after #12 P0)

Tool: [cloudflare/security-audit-skill](https://github.com/cloudflare/security-audit-skill). A single run finds
roughly half of what repeated runs find, so plan several runs per target, with Docker available so findings can be
validated instead of left as `needs_validation`.

| Target | Focus |
|---|---|
| `libs/core/jllm-harness` | path jail, permissions, taint, hooks, SSRF guard, flows |
| sandbox agent and `ContainerRegistry` | container escape, mounts, env leakage |
| `jllm-web` auth | OIDC, sessions, CSRF, login throttling, admin API |
| MCP and REST/OpenAPI clients | injection, credential handling, untrusted tool output |
| `jllm-cli` | folder trust, repo-supplied config |

- [ ] 3–5 runs per target; keep `coverage_ledger.json` and `findings.json`
- [ ] Triage confirmed findings into private advisories (exploitable) or issues (hardening)
- [ ] Publish a summary in `docs/security/ai-audit-<date>.md`: scope, runs, finding counts by verdict, links to fixes
- [ ] Add a regression test for every confirmed finding

## P3: Crowdsourced and external review

- [ ] Register the repository on huntr
- [ ] Apply to NLnet NGI Zero (grant can include an audit) and/or OSTIF
- [ ] Prepare the scope package: security model, architecture and trust boundaries (#18 inventory), hardened
      config (`runConfig/webSafe`), test deployment instructions, CI status, AI-audit summary
- [ ] After the audit: publish the report, advisories and fix releases

## README updates

- [ ] "Production status" table: link `SECURITY.md`
- [ ] Wording, until P3 is done: "Automated and AI-assisted reviews: yes (links). Independent human audit: not yet."
- [ ] After P3: link the audit report and drop "no external security audit"

## Done when

- `SECURITY.md` is live, and CI with CodeQL, Dependency-Check and Scorecard is green on `main`
- AI-audit summary is published and all confirmed findings are fixed or tracked
- External audit report is published, or a funding application is submitted and linked here

Related: #12, #14, #18, #23
