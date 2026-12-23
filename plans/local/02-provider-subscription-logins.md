# Provider subscription logins (vendor-specific OAuth)

The `OAuthLogin` ServiceLoader and generic logins exist; vendor-specific ones are missing.

- [ ] Check each vendor's terms for third-party clients before implementing; drop vendors that forbid it.
- [ ] One `OAuthLogin` implementation per allowed vendor, with docs in the provider-auth guide.
- [ ] Tests with a fake IdP.

Not planned, kept in mind: provider-side limits on per-user keys; an in-JLLM daily token cap (needs per-provider
prices); other gateways (Envoy AI Gateway, Kong, Portkey).
