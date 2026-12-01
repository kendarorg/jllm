# jllm-harness-spring-starter

The agent harness as Spring beans, without the web layer. With this starter on the class path, `jllm.harness.*`
(`HarnessProperties`) configures a `ModelClient` and an `AgentHarness` (`JllmHarnessAutoConfiguration`).

```
jllm-harness  <-  jllm-harness-spring-starter  ->  ModelClient + AgentHarness beans
```

- The harness picks up the `HarnessTool` and `HarnessPlugin` beans and one bean each of `HarnessMetrics`,
  `ToolApprovalPolicy`, `ChatSessionStore`, `SubAgentRunLog`, `StateStore`, `SandboxExecutor`, `CredentialResolver`,
  `TokenStore`, `UserPolicyResolver`, `HarnessPrincipalDirectory` (user id to principal with roles). A bean of the application replaces any default (`ModelClient`, `HarnessPricing`,
  `AgentHarness`).
- Hooks: a `HarnessHookRegistration(event, hook)` bean registers `hook` on `event` (`@Order` orders them). A `Hook` has no
  event, so a bare `Hook` bean is ignored.
- Not for use next to `jllm-web-spring-starter`'s own configuration: if an `AgentHarness` bean exists, this one stands back.
- The API key comes from `<PROVIDER>_API_KEY` (or `jllm.harness.api-key`); a keyed provider without a key fails the start
  naming the variable. The key is redacted in `toString()` of the properties and of the provider settings records.
- Defaults are safe: approvals are asked, `jllm.harness.unattended=false`, no way to skip permissions.

Properties and examples: [Spring Boot guide, Path B](../../docs/getting-started/spring-boot.md#path-b-the-harness-beans-no-web-layer).

Tests: `JllmHarnessAutoConfigurationTest` (defaults, binding, tool beans, own beans, hook registrations, principal directory, disabled, missing key, redaction);
no LLM or Docker.
