# JLLM in a Spring Boot application

The harness has no Spring dependency, so it runs in any Spring Boot application as plain beans. Everything on this
page is either a shipped starter (Paths A and B) or a **recipe** for your own code. The web layer is
`jllm-web-spring-starter` (Path A), over the framework-free handlers of `jllm-web-commons`; it is what `jllm-web` uses.
The harness alone is `jllm-harness-spring-starter` (Path B).

| Path | You get | You write |
|---|---|---|
| **A. `jllm-web-spring-starter`** | chat REST + SSE API, file API, OAuth callbacks, `jllm.*` properties, plugin host | three small interfaces (identity) |
| **B. `jllm-harness-spring-starter`** | the `AgentHarness` and its model client as beans, `jllm.harness.*` properties | your tools and your API or UI |

Both can be combined: the web layer is itself a Spring bean configuration over the same harness. The handlers of
`jllm-web-commons` know no web framework, so another one can mount them with its own thin layer.

## Path A: the web API in your application

Add the dependency (`org.kendar.llm:jllm-web-spring-starter`). Its auto-configuration (`JllmWebAutoConfiguration`)
registers the harness, the chat controllers and the web plugin host. The properties use the prefix `jllm.`
([full table](../../jllm-web/README.md#configuration)):

```properties
jllm.provider=anthropic
jllm.model=claude-sonnet-4-5
jllm.workdir=/var/lib/jllm
jllm.web.public-url=https://agents.example.com
spring.mvc.async.request-timeout=-1
```

Without more, every request is refused (401): the three interfaces default to "nobody", "no chat" and "no tools".
Supply them as beans; they replace the defaults (`@ConditionalOnMissingBean`).

```java
@Bean
WebAuthentication webAuthentication() {
    return new WebAuthentication() {
        public Optional<Principal> current(Cookies cookies) {   // the request's cookies; Spring Security needs none
            // bridge from Spring Security
            var auth = SecurityContextHolder.getContext().getAuthentication();
            if (auth == null || !auth.isAuthenticated() || auth instanceof AnonymousAuthenticationToken) {
                return Optional.empty();
            }
            boolean admin = auth.getAuthorities().stream().anyMatch(a -> a.getAuthority().equals("ROLE_ADMIN"));
            return Optional.of(new Principal() {
                public String id() { return auth.getName(); }
                public boolean admin() { return admin; }
            });
        }
        public Set<String> openPaths() { return Set.of(); }   // sign-in is Spring Security's job
    };
}

@Bean
ChatAccess chatAccess() {
    return (user, chat) -> user.admin() || user.id().equals(chat.principal());   // the id the chat was created with
}

@Bean
HarnessIdentity harnessIdentity(MyToolPolicy policy) {
    return new HarnessIdentity() {
        public CredentialResolver credentials() { return policy.credentials(); }
        public UserPolicyResolver policies() { return policy.resolver(); }   // which tools per user
        public Function<String, HarnessPrincipal> principals() { return policy::principal; }
    };
}
```

Override `ChatAccess.visibility(user)` (a `ChatVisibility`) to let the store filter the chat list; the default loads every chat and `canSee` filters.

`ChatSessionData.principal()` is the user id given when the chat was created. Because the API reads the
principal from `WebAuthentication`, the existing Spring Security filter chain and session or JWT handling stay yours.
Keep `/api/**` authenticated and CSRF-protected the way you do for any browser API.

Stores follow the same rule: declare a `ChatSessionStore`, `SubAgentRunLog`, `StateStore` or `SettingsSource` bean and
it replaces the file default.

## Path B: the harness beans, no web layer

Add `org.kendar.llm:jllm-harness-spring-starter` (it brings `jllm-harness`) and configure it:

```properties
jllm.harness.provider=anthropic
jllm.harness.model=claude-sonnet-4-5
jllm.harness.max-turns=40
jllm.harness.settings-file=/etc/myapp/harness.json
```

The API key is read from the environment variable `<PROVIDER>_API_KEY` (`ANTHROPIC_API_KEY`, ...). Keep it there or in
a secret store; `jllm.harness.api-key` exists but a value in a properties file is easy to commit. A provider that needs a
key and has none stops the start with a message naming the variable, never a value. `ollama` and `llamacpp` need none.

| Property | Default | Meaning |
|---|---|---|
| `jllm.harness.enabled` | `true` | `false` removes the auto-configuration |
| `jllm.harness.provider` | `anthropic` | `anthropic`, `openai`, `openaiGpt62`, `gemini`, `grok`, `qwen`, `llamacpp`, `ollama` |
| `jllm.harness.api-key` | none | falls back to `<PROVIDER>_API_KEY`; never printed |
| `jllm.harness.base-url`, `model` | provider default | endpoint and model override |
| `jllm.harness.max-tokens` | `8192` | output limit of one response |
| `jllm.harness.max-turns` | `0` | model calls per user turn; 0 = harness default |
| `jllm.harness.system-prompt` | none | appended to the built-in prompt |
| `jllm.harness.settings-file` | none | harness settings JSON (MCP servers, REST APIs, permissions); secrets as `${ENV_VAR}` |
| `jllm.harness.standard-tools` | `true` | built-in tools (files, shell, ...); `false` leaves only your `HarnessTool` beans |
| `jllm.harness.unattended` | `false` | no human answers approvals: a call that would ask is denied, not waited for |

Prices for the cost estimate are the `pricing` of each provider in the settings file ([Observability](../enterprise/observability.md#cost-control)).

The auto-configuration (`JllmHarnessAutoConfiguration`, typed as `HarnessProperties`) registers a `ModelClient` and an
`AgentHarness` (closed with the context, so sandbox containers are cleaned up). The harness picks up, when the context
has them: every `HarnessTool` and `HarnessPlugin` bean, and one bean each of `HarnessMetrics`, `ToolApprovalPolicy`,
`ChatSessionStore`, `SubAgentRunLog`, `StateStore`, `SandboxExecutor`, `CredentialResolver`, `TokenStore` and
`UserPolicyResolver`; every `HarnessHookRegistration` bean is registered as a hook on its event, and a
`HarnessPrincipalDirectory` bean maps a user id to its principal (roles, attributes). Declare your own `ModelClient` or `AgentHarness` bean and it replaces the default.
A `Hook` has no event of its own, so a hook is a registration: `new HarnessHookRegistration(HookEvent.PRE_TOOL, ctx -> ...)`
(a bare `Hook` bean is ignored; `@Order` sets the order). The principal directory is its own type because a plain
`Function<String, HarnessPrincipal>` bean would match every function of the context:

```java
@Bean HarnessHookRegistration auditTools(AuditLog log) {
    return new HarnessHookRegistration(HookEvent.PRE_TOOL, ctx -> { log.tool(ctx); return HookResult.allow(); });
}
@Bean HarnessPrincipalDirectory principals(UserRepo users) {
    return id -> new HarnessPrincipal(id, users.rolesOf(id), Map.of());
}
```

Without further beans the chats are in memory and a tool that is not read-only asks for approval. The starter stands
back if another `AgentHarness` bean exists, as with `jllm-web-spring-starter`.

Safe defaults: approvals are asked (`ToolApprovalPolicy.byKind()`); there is no switch for skipping permissions; the
key never appears in `toString()`, logs or the Actuator `configprops` endpoint (Actuator masks values whose name contains
`key` unless you set `management.endpoint.configprops.show-values=ALWAYS`; leave that off in production). Put the
settings file outside the web root and out of version control if it holds anything but `${ENV_VAR}` references.

## Your services as tools

A tool is a bean: name, description, JSON schema, group and kind. `SimpleTool` is final, so declare it in a `@Bean`
method (or implement `HarnessTool` in a `@Component`).

```java
@Bean
HarnessTool invoiceGet(InvoiceService invoices) {
    return new SimpleTool("invoice_get", "Get one invoice by number. Returns JSON.",
            SimpleTool.schema("number", "Invoice number"),
            "Billing", ToolKind.READ_ONLY,
            (ctx, in) -> invoices.findAsJson(in.path("number").asText()));
}
```

Rules that matter in a Spring application:

- **Kind is a promise.** `READ_ONLY` never asks. A tool that changes anything is `OTHER`, so it asks for approval.
- **Security is yours.** The tool runs in the harness's thread, not in an HTTP request, so there is no
  `SecurityContext`. `ctx.chatId()` identifies the chat; the user is `harness.sessions().get(ctx.chatId()).principal()`
  (the id passed to `sessions().create(title, principal)`). Call services with that identity, for example through a
  method that takes the user, or by setting a security context for the duration of the call.
- **Transactions** do not span a chat. Each tool call is one unit; keep your `@Transactional` boundary inside the
  service the tool calls.
- **Validate input** in the tool or the service. The model is an untrusted caller.

## Starting a chat from a service

```java
@Service
class SupportAgent {
    private final AgentHarness harness;
    SupportAgent(AgentHarness harness) { this.harness = harness; }

    String open(String userId, String firstMessage, Consumer<AgentEvent> sink) {
        String chatId = harness.sessions().create(null, userId).chatId();
        harness.subscribe(chatId, 0, sink);             // AgentEvent(seq, type, data): text, tool_call, approval_request, run_finished
        harness.start(chatId, firstMessage);            // returns at once; the run is on a virtual thread
        return chatId;
    }
}
```

`start` does not block. Forward events to the client with `SseEmitter`, a WebSocket or a message queue, answer
approvals with `resolveApproval(chatId, approvalId, approved, edited, remember, rememberDir)`, and cancel with `cancel(chatId, kill)`. The event
contract is in [USAGE](../reference/usage.md).

## Metrics and tracing

`HarnessMetrics` maps directly to a Micrometer `MeterRegistry`; hooks give you OpenTelemetry spans. Both recipes are in
[Observability](../enterprise/observability.md).

## Configuration from `application.yml`

The provider, model and limits are `jllm.harness.*` (Path B). The harness settings (MCP servers, REST APIs, permissions,
sandbox) are a JSON file, named by `jllm.harness.settings-file`. Secrets use `${ENV_VAR}` references inside the file.

## Running next to Spring AI or LangChain4j

Nothing prevents both on one classpath. A common split: Spring AI or LangChain4j for retrieval and simple completions,
JLLM for the agent that must act under approval and sandbox control. They do not share a tool model, so wrap a Spring
AI `@Tool` or a LangChain4j tool method in a `HarnessTool` (a few lines) rather than registering it twice. See
[JVM landscape](../comparisons/jvm-landscape.md).

## Gotchas

- Event streams must not time out: `spring.mvc.async.request-timeout=-1`, and no proxy buffering.
- One process per history directory: the harness locks it at startup, so two application instances cannot share a
  `workdir`. Give each instance its own, or supply your own stores ([Deployment](../enterprise/deployment.md)).
- Close the harness on shutdown (`destroyMethod = "close"`) so sandbox containers are cleaned up.
- Virtual threads run the agent loop; avoid `synchronized` blocks around blocking calls inside your tools on
  Java 21.
