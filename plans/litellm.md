# LiteLLM integration: open items

NO RETROCOMPATIBILITY

The integration is implemented. Behaviour and setup are described in the LiteLLM guide and the role-limits page under
`docs/`. Source is the truth. Only unverified points remain.

## Open

**Decided:** both items need a running LiteLLM proxy and a real model; the agents cannot run them. Owner task
(at pilot setup, on the pilot's proxy).

1. Unconfirmed against a real pinned proxy: the `/key/delete` reply for an unknown alias; `keys[].key_alias` in
   `/user/info`.
2. Smoke test against a real pinned proxy (streaming with `stream_options.include_usage`, tool calls, 429/400).
