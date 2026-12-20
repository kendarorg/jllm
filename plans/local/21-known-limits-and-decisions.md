# Accepted limits and standing decisions (documentation)

Not work items: put them in `docs/enterprise/roadmap-and-limits.md` before the plans are removed. Checked 2026-12-11: the other lines (sandbox default, MCP stdio, path-jail race, `who` label, file mode, audit/SCIM, role at sign-in, SAML broker, backup module, mutual TLS, text-only input) are already there.

- [ ] Missing from `roadmap-and-limits.md`:
  - a full sign-in throttle table (10,000 locked keys) refuses every new sign-in, by decision (fail closed);
  - prompt injection not solved (only in `authn-and-authz.md`, `pilot_template.md`);
  - LiteLLM verified only against a fake upstream (only in `litellm-smoke.md`);
  - shell writes over a workspace quota are not blocked (the Docker sandbox row says it only for a scope change);
  - the CLI raises no sandbox events (only in `guides/sandbox.md`);
  - no compatibility overloads or shims: internal rule, add only if wanted in the docs.
