# jllm-micrometer-spring-starter

With this starter on the class path of the web application the harness records Micrometer metrics (plugin
[`jllm-micrometer`](../../plugins/jllm-micrometer)):

| Meter | Tags |
|---|---|
| timer `jllm.llm.duration` | `agent`, `outcome` (`ok`/`error`) |
| timer `jllm.tool.duration` | `tool`, `outcome` |
| counter `jllm.llm.tokens` | `agent`, `type` (`input`, `output`, `cache_read`, `cache_creation`) |
| counters `jllm.llm.errors`, `jllm.tool.errors`, `jllm.agent.errors` | `agent` / `tool` |
| counter `jllm.agent.runs` | `agent`, `outcome` |
| counter `jllm.sandbox.events` | `action` (`start`, `stop`, `backup`, `remove`, `drop`, `sweep`) |
| gauge `jllm.sandbox.containers` | sandbox containers tracked, as of the last event |
| counter `jllm.runs.failovers` | `outcome` (`resumed`, `restarted`, `finished`): runs this node took over from a node that died |

```
jllm-micrometer  <-  jllm-micrometer-spring-starter  ->  HarnessPlugin bean  ->  jllm-web-spring-starter installs it
```

- The plugin is a `HarnessPlugin` bean (`MicrometerPlugin`); `jllm-web-spring-starter` installs every `HarnessPlugin` bean
  like a plugin passed in code, so no entry under `plugins` is needed (an entry `micrometer` with `enabled: false` switches
  it off).
- The sandbox meters come from a `MicrometerSandboxMetrics` bean (a `HarnessMetrics`); an application `HarnessMetrics` bean replaces it.
- Which registry: the application's single `MeterRegistry` bean (Spring Boot Actuator's composite), else
  `Metrics.globalRegistry`. Exposing the meters (Prometheus, OTLP, ...) is the application's, as usual.
- `jllm.micrometer.enabled=false` removes the auto-configuration. Define your own `MicrometerPlugin` bean to replace it.
- Do not also put `jllm-micrometer-*-jar-with-dependencies.jar` (id `micrometer`) in the plugin directory.
- Version: `micrometer-core` is pinned in the root pom (`micrometer-core.version`, the one Spring Boot 3.5 manages).

Tests: `JllmMicrometerAutoConfigurationTest` (the application's registry, global fallback, own bean, property, class absent);
no LLM or Docker.
