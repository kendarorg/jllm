# jllm sample

A running jllm on the offline [`fake` model](../../docs/guides/fake-provider.md): one web application with SQLite storage
and several roles, and one interactive CLI. No sandbox containers: roles have no sandbox, so the only cage is the
JavaScript one (`run_js`); the file tools and `bash` are refused for every role.

```sh
docker compose up -d --build      # first build compiles jllm: several minutes
docker compose run --rm cli       # interactive terminal agent
docker compose down -v            # stop and drop the data
```

Web: http://localhost:8080 (published on the host's loopback only).

| User | Password | Role | Tools | Approval |
|---|---|---|---|---|
| `admin` | `password123` | `admin` | all, administration, workflows | ask |
| `poweru` | `password123` | `poweru` | all except `bash` | ask |
| `operator` | `password123` | `operator` | all except `bash` | off |
| `reader` | `password123` | `reader` | `run_js`, web read tools, read-only | off |
| `guest` | `password123` | `guest` | `run_js` | ask |

All passwords are `password123`: **demo only**, never expose this stack.

Try in a chat: `!help`, `!list`, `!use run_js` (answer the prompts, approve as `poweru`), `!cannedlist ["hello", {"toolUses":[{"name":"run_js","input":{"code":"1+1"}}]}]`.

Files: `config/application.properties` (web), `config/web/settings.json` (plugins; imported once into the SQL store at first start), `config/cli-settings.json`, `seed.sh`
(roles and users, runs once after the web is healthy), data in the `web-data` volume (`/data/jllm.db`).
