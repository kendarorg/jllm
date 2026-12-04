# LiteLLM integration: open items

NO RETROCOMPATIBILITY

The integration is implemented. Behaviour and setup are described in the LiteLLM guide and the role-limits page under
`docs/`. Source is the truth. Only unverified points remain.

## Open

**Status 2026-12-04:** smoke run against a real LiteLLM proxy (`main-v1.80.0-stable`) with a FAKE upstream model
(`samples/fakeLlm-openai`, `scripts/test/litellm_smoke.py`, [docs](../docs/enterprise/litellm-smoke.md)): key creation,
limits, spend sync, RPM 429, budget block, key delete on user delete verified. Still owner tasks on the pilot's proxy with a
real model: items 1 and 2 below (non-streamed answers verified here; the vendor's streaming usage and tool calls are not).

1. Unconfirmed against a real pinned proxy: the `/key/delete` reply for an unknown alias; `keys[].key_alias` in
   `/user/info`.
2. Smoke test against a real pinned proxy (streaming with `stream_options.include_usage`, tool calls, 429/400).
