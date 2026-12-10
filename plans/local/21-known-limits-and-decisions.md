# Accepted limits and standing decisions (documentation)

Not work items: put them in `docs/enterprise/roadmap-and-limits.md` (check each is there) before the plans are removed.

## Known limits (accepted)

- Default sandbox has no isolation.
- A full sign-in throttle table (10,000 locked keys) refuses every new sign-in, by decision (fail closed).
- MCP stdio servers on the CLI run as the JVM user, accepted by decision (the web ignores them).
- Path-jail residual race on Windows.
- Flow `who` label is shown, not enforced.
- File mode is a single instance; one web node.
- No external security audit; SCIM not planned.
- Role evaluated at sign-in only; prompt injection not solved; text-only model input; LiteLLM verified only against a fake upstream.

## Decisions

- No native SAML: IdP broker (Keycloak or similar) with OIDC to jllm.
- Backup/restore: own module `web/jllm-web-backup`; no porting between store kinds.
- Mutual TLS for the Docker daemon: deferred.
- Shell writes over a workspace quota are not blocked (documented); the CLI raises no sandbox events (documented).
- No compatibility overloads or shims: change signatures and fix callers.

- [ ] Verify every line above appears in the docs; add the missing ones.
