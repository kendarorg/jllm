# jllm-harness-llm-google

Native Google Gemini client for the harness (`ModelClient` SPI), registered for the provider type `gemini` through
`GoogleModelClientProvider` (`META-INF/services/org.kendar.llm.harness.llm.ModelClientProvider`). It replaces the
earlier route through Google's OpenAI-compatible endpoint.

- `GoogleModelClient`: `POST {baseUrl}/models/{model}:generateContent` and `:streamGenerateContent?alt=sse`
  (default `baseUrl` `https://generativelanguage.googleapis.com/v1beta`, default model `gemini-2.5-pro`). Same retry,
  backoff, cancel and streaming behavior as the other clients (`StreamingCall`); the conversation stays in
  Anthropic-style content blocks and is translated to `contents`/`parts`.
- `GoogleNativeTool` / `GoogleNativeTools`: the server-side tools `google_search`, `google_url_context` and
  `google_code_execution` (group `Google`). They are registered like any tool, are **off until a person turns them
  on**, and with this client become the native `googleSearch`, `urlContext` and `codeExecution` entries of the request.
  With another provider a call fails with a clear error. What Google ran is returned as `server_tool` content blocks
  that the agent loop turns into a `server_tool` event, taints the chat for, and drops from the log.
- The `grounding` provider setting (default off) adds `googleSearch` to every request of the provider.

## Security

- The API key is sent only as the `x-goog-api-key` header (also a per-user key, see `ProviderTokenLogin`); never in
  the URL, a log line, an error message or `toString()`.
- Everything from `groundingMetadata`, `urlContextMetadata` and code execution is untrusted web content: only http(s)
  URLs without whitespace or control characters are kept (max 10 sources, 300 characters each), no titles, queries or
  snippets; the source list is a text block that says it is data; event texts are cleaned and capped at 500 chars.
- A `server_tool` block taints the chat (writes and shell runs after it ask for approval) and grants nothing.
- The model name is checked (`[A-Za-z0-9._-]`) before it becomes part of the URL path.

Tests use a JDK `HttpServer`; no network, no LLM, no Docker.
