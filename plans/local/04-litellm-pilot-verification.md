# LiteLLM: verify against a real proxy and real model (owner)

The integration was verified only against a fake upstream (`scripts/test/litellm_smoke.py`).

- [ ] `/key/delete` reply for an unknown alias.
- [ ] `keys[].key_alias` in `/user/info`.
- [ ] Streaming usage and tool calls through the proxy.
- [ ] Keycloak menu names in the broker walkthrough.
- [ ] Update `docs/enterprise/litellm-smoke.md` with the results; fix code where the proxy differs.
