# Roadmap and limits

## Known limits today

| Area | Limit |
|---|---|
| Identity | one OpenID Connect provider; IdP group to role mapping (off by default) applies at sign-in only, from the ID token only (no Graph or userinfo call); no SAML or SCIM ([Identity and access](identity-and-access.md), [IdP role mapping](idp-role-mapping.md)) |
| Web application | a reference front end: no TLS termination, sign-in lockout is the only rate limit; run behind a proxy |
| Stores | memory and files in the library; `jllm-web` ships SQL stores (SQLite, MySQL, PostgreSQL); no importer of an existing `webauth/` folder; one instance only (file mode), no shared run state |
| Network guard | `web.blockLocalHost` / `web.blockExtraAddresses` cover only `web_fetch` and `web_download` (checked address pinned for the connection); MCP, REST, OIDC and model traffic is not guarded (use an egress proxy). If another `InetAddressResolverProvider` is installed in the JVM the pin is off and a warning is logged. The remote Docker daemon accepts plain http unless `sandbox.docker.allowInsecure=false`; the in-container daemon speaks plain HTTP only (https needs a TLS-terminating proxy in front of it; native TLS is a TODO) |
| Integrations | no Spring Boot starter for the harness itself (`jllm-web-spring-starter` covers only the web REST and SSE API) and no Micrometer or OpenTelemetry module: [recipes](../getting-started/spring-boot.md) only |
| Model credentials | a global key, or each user's own key or OAuth login, per provider ([Provider authentication](../guides/provider-auth.md)); the shared OAuth login cannot be limited to chosen users or roles; no OAuth login for a vendor subscription |
| Flows | the `who` label of a question is shown, not enforced |
| Isolation | the web gives a role no sandbox by default (no files, no shell); the `shared-local` sandbox is confined only on Linux with `bwrap`; on the CLI, MCP stdio servers run as the JVM user (the web ignores them) |
| Path jail | on Windows, and on file systems without secure directory streams, a junction swapped in between check and use is a residual race (accepted: creating one needs a host shell, which has no jail); the shell tools are not covered ([tools guide](../guides/tools.md#links-that-leave-the-work-dir-filesexternallinks)) |
| `run_js` | the limits are guesses to tune with eval data (`maxInnerCalls` 200, `loop.innerCallsPerTurn` 10); GraalJS is not shipped in the jars and must be fetched ([JS guide](../guides/js.md)) |
| Assurance | no external security audit, no certification ([security model](security-model.md#6-what-it-does-not-cover)) |

## Future work

Features jllm does not have yet, taken from the gaps in [HARNESSES-COMPARE](../comparisons/harnesses-compare.md). Nothing here is
scheduled. Each item says what it is and how it could fit the harness. Model streaming, stuck detection and
verify-on-stop are implemented (see [HISTORY](../reference/history.md#12-loop-guards-and-streaming)).

## Messaging gateway (chat apps)

Talk to the agent from Telegram, Discord, Slack, WhatsApp and similar apps instead of the terminal or the web chat
(Hermes Agent has this).

- The relay is small with the existing API: map a chat-app conversation to a `chatId` (`sessions().create`), call
  `subscribe` and `start`, and send the answer back on `run_finished`. Lines starting with `/` can go through
  `SlashCommands`.
- The work is in the rest: approvals need a chat-side prompt (buttons, or a yes/no reply) that ends in
  `resolveApproval`; only allow-listed users may talk to it, because they run tools on the host; long answers must be
  split to the app's message limit; messages sent during a run go to `steer` or `followUp`.
- Best as a separate module (for example `jllm-gateway`), so the harness keeps no chat-app SDKs.

## Provider subscription logins

Log in to a model provider with a subscription account instead of an API key (Pi, OpenCode, Qwen Code and Hermes Agent
do). Per-user keys and generic OAuth per provider exist ([Provider authentication](../guides/provider-auth.md)); a login for a specific vendor's subscription is separate work. jllm has the generic OAuth utilities, MCP, REST API and provider OAuth (per user or shared), the `TokenStore` (file or OS secret store) and `/login`, but no vendor-specific subscription login.

- Implement `OAuthLogin` per provider, discovered through `ServiceLoader` as now, and let a provider entry in the
  settings use the stored token instead of `apiKey`, refreshing it when it expires.
- Each provider has its own flow (device code or browser redirect) and its own terms of use for third-party clients;
  check both before building one.

## Browser automation

A tool group that drives a real browser: open pages, click, fill forms, read the rendered page, take screenshots
(Hermes Agent has this). Today there are `web_fetch` and `web_search` only, which do not run JavaScript.

- Ship it as an optional tool set (`HarnessToolSet`) backed by a browser driver, for example Playwright, so the core
  keeps its small dependency list.
- It should run inside the sandbox, not on the host browser profile.
- Pages are outside content: the output must go through the existing output sanitizer and taint gating, and
  state-changing actions (click, submit) need approval like other non-read-only tools.
- Screenshots need image input in the model clients, which is also missing.

## Custom prompt templates

User-defined commands such as `/review src/Foo.java`, stored as markdown files with placeholders (`$1`, `$@`), as in
Pi, OpenCode and Qwen Code. Today only Java plugins can add slash commands (`SlashCommands.register`).

- Load `*.md` files from a settings-defined directory (user and project level) and register each as a command with the
  file name as its name and the first line as its description.
- Expand `$1`, `$2`, `$@` from the typed arguments and send the result to the model as the user message.
- Reuse the same lookup rules and name-clash check that skills and plugin commands already use.
