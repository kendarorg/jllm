# jllm-setup

The guided setup: a local browser wizard that builds a real jllm configuration. The shipped configurations (`unsafe`,
`webSafe`, `cliSafe`) are for testing; this module writes the one of an installation.

Full guide: [Guided setup](../../docs/getting-started/setup-wizard.md).

## What it writes

- the store (files, SQLite, MySQL or PostgreSQL), the sign-in mode and the OIDC provider;
- model providers, plugins, REST APIs and MCP servers, each with a connection test;
- the Docker image catalog, the roles (tool patterns, sandbox kind, budget and limits) and the users;
- the start command of jllm-web or jllm-cli, and a zip with the SQL script and start scripts;
- for the web, a Docker Compose zip (jar, lib-ext, plugins, seeded database, Caddy TLS proxy, optionally 2 to 8 nodes
  with Redis and a MinIO snapshot store, `.env` with generated secrets), written into the draft folder and shown in the file manager.

A security level (quick start, standard, hardened) sets the defaults, and the review step lists every setting weaker
than the level before anything is written. Apply validates the result with jllm's own readers and backs up the
previous state.

It does not set the properties of the server process (bind address, TLS proxy, `JLLM_TOKEN_KEY`, the Redis cluster):
see [Securing a deployment](../../docs/enterprise/securing-and-enterprise-setup.md) and
[Deployment](../../docs/enterprise/deployment.md).

## Run

```sh
wizards/run-setup.sh            # .\wizards\run-setup.ps1 on Windows: builds when needed, then starts
```

The server listens on `127.0.0.1` only, and every call must carry the random token of the printed address.

## Packages

| Package | Content |
|---|---|
| `org.kendar.llm.setup` | `SetupMain`, the HTTP server, the browser launcher |
| `api` | the HTTP API of the wizard, the folder browser |
| `draft` | the draft and its store, start sources, ready-made setups, `setup.json` |
| `group` | one class per wizard step: start, providers, plugins, integrations, catalog, roles, users |
| `probe` | connection, reachability and Docker tests |
| `apply` | review, apply with backup, export zip, Docker Compose bundle, run command |

The module is not published to Maven Central: it ships in the release zip and as a separate file of each release.
