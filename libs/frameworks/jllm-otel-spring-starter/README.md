# jllm-otel-spring-starter

With this starter on the class path of the web application the harness emits OpenTelemetry spans (plugin
[`jllm-otel`](../../plugins/jllm-otel)): `invoke_agent <agent>` per agent run (a sub-agent is a child of the agent that
started it), `chat` per model call and `execute_tool <tool>` per tool call, with the `gen_ai.*` attributes, token usage,
`jllm.chat.id` and ERROR status on failure. Details of the spans: [extending](../../../docs/guides/extending.md#tracing).

```
jllm-otel  <-  jllm-otel-spring-starter  ->  HarnessPlugin bean  ->  jllm-web-spring-starter installs it
```

- The plugin is a `HarnessPlugin` bean (`OtelPlugin`); `jllm-web-spring-starter` installs every `HarnessPlugin` bean like a
  plugin passed in code, so no entry under `plugins` is needed (an entry `otel` with `enabled: false` switches it off).
- Which `OpenTelemetry`: the application's single `OpenTelemetry` bean, else `GlobalOpenTelemetry` (the OpenTelemetry
  Java agent or a globally registered SDK). Without any SDK the spans are no-ops. The starter brings only
  `opentelemetry-api`; the SDK and an exporter are the application's.
- `jllm.otel.enabled=false` removes the auto-configuration. Define your own `OtelPlugin` bean to replace it.
- Do not also put `jllm-otel-*-jar-with-dependencies.jar` (id `otel`) in the plugin directory: two plugins with one id stop
  the start.

Tests: `JllmOtelAutoConfigurationTest` (bean, the application's `OpenTelemetry`, global fallback, own bean, property,
class absent); no LLM or Docker.
