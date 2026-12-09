# Fake provider

`fake` is an offline, deterministic model provider (module `jllm-harness-llm-fake`, model `echo`). It needs no key and no
network. Use it to drive the harness by hand (approvals, tool calls, flows) or from tests. It echoes your input, lists and
calls the tools the agent may use, and replays canned responses.

Choose it like any provider: `--provider fake` (CLI), or a provider of `type: fake` in the settings (also the built-in name
`fake`). No `apiKey`, no `baseUrl`.

| Setting | Meaning |
|---|---|
| `latencyMs` | optional delay in ms before each reply and between stream chunks (default 0; `fake` only; not negative). `!latency` changes it for one chat |

## Input

Commands start with `!` and are case-insensitive. Any other input is answered `echo <input>`. An unknown command prints
the `!help` text.

| Command | Effect |
|---|---|
| `!help` | the list of commands |
| `!list [all]` | the tools, MCP tools and APIs the agent may use (after governance filtering): `name — description` |
| `!list tools\|mcp\|apis [filter]` | one group, names containing the filter (case-insensitive) |
| `!use <name>` | asks every parameter one by one (`!null` = JSON null, `!cancel` = abort), then makes a real tool call that goes through the normal allow/ask/deny gate; the next reply is the tool result as is |
| `!cannedlist <json array>` | replaces the canned responses; the first entry is the reply to this command, then one per turn; invalid JSON is an error and changes nothing |
| `!canned` | records canned responses, one per message; `!canned end` plays them from the next turn, `!canned clear` drops them |
| `!latency [ms]` | shows or sets the delay |

A canned entry is a string (plain text) or an object:

```json
{ "text": "optional", "toolUses": [{"name": "read_file", "input": {"path": "a.txt"}}],
  "stopReason": "end_turn", "error": {"status": 429, "message": "rate limited"} }
```

`error` makes the call fail with a model error `Fake API error <status>: <message>` (the status is only part of the message; `status` defaults to 500, `message` to empty). Fallback providers run; provider-level HTTP retries do not (the fake provider defaults to 0 retries and does not classify the status).

## State

The canned queue, the recording mode, a pending `!use` and the latency are kept **per chat**: the main agent and its
sub-agents share them, other chats do not. A resumed conversation rebuilds the state by replaying its user turns. Streams
are sent in word-sized chunks; token usage is estimated as characters / 4.

While the fake provider is active the model parallelism is forced to 1, so the shared state is consumed in a
deterministic order.
