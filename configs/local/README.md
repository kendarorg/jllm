# Personal configurations

Everything in this folder except this file is ignored by git: put here the configurations of your own machines (models,
endpoints, hardware limits) and point an IDE run configuration or a runner at them.

A configuration has the shape of the shared ones next to this folder:

```
configs/local/<name>/
  settings.json            CLI settings (--settings)
  config/settings.json     web settings (--jllm.config-dir)
  application.properties   web app properties (optional, --spring.config.additional-location)
```

Example `config/settings.json`:

```json
{
  "sandbox": { "docker": { "allowInsecure": true } },
  "execution": { "maxParallel": 4 }
}
```
