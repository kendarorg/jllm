# Backup / restore of web settings, with maintenance mode

NO RETROCOMPATIBILITY

## Goal

An admin exports the configuration of a JLLM web installation as one archive and restores it later (same or another
instance). A maintenance mode blocks requests during the restore so none sees a half-applied state. Web only; the CLI
has no admin store.

## Status

Implemented 2026-12-03 as E1 ([enterprise](enterprise.md) D4): module `web/jllm-web-backup` (archive, sections, restore
service, scheduler, admin API, Spring wiring), `MaintenanceState` and its `Gate` check in `web/jllm-web-commons`, UI tab
`BackupPanel.js`, docs [Backup and restore](../docs/enterprise/backup-and-restore.md) with the manual restore exercise.
Tested on the file and SQLite stores (`BackupRestoreTest`, `MaintenanceWebTest`, `ArchiveTest`, `MaintenanceStateTest`).

Differences from the design below (decided while building, all deliberate):
- The maintenance flag is mirrored in the settings sink (host section `web.maintenance`, file and SQL), not in a new
  `Schema` step: nodes of one SQL store poll it with `jllm.maintenance.poll-seconds`.
- No single SQL transaction and no temp-dir swap (that needs store-specific hooks the file and SQL stores do not have):
  the sections are applied one by one and a failure applies the pre-restore backup (rollback point) in `replace` mode;
  the node stays in maintenance. An interruption (process kill) during apply is recovered by hand from the rollback point.
- Schedule property is `jllm.backup.schedule` (D4), not `cron`; the scheduled backup can include chats, files and secrets
  (`jllm.backup.include-*`, passphrase from `jllm.backup.passphrase-env`).
- The server backup is `POST /api/admin/backups`; `POST /api/admin/backup` streams.
- Not done: the web jar subcommands `backup`, `restore`, `maintenance` and `/settings export|import` of the CLI; a final SSE
  event to open streams when entering maintenance; the LiteLLM key sync after a restore (keys follow the next sign-in or
  the admin sync); backing up sub-agent run logs, mnemonic and state stores; PostgreSQL and MySQL are not exercised by an
  automated restore test.
- Reused from E6: the walk of a chat workspace (no links, no `.jllm`) mirrors `UserDataSteps`; the per-user `UserLifecycle`
  export is not reused (it is lossy by design: no password hash, no secrets), the backup reads the repositories directly.

## Design

Contents
- Included: global settings layer (providers, defaultProvider, tools, MCP/REST sources, permissions); stored settings
  sections of the sink (incl. `web.roleMapping`, the IdP role-mapping options); roles (incl. `settings`: `sandbox`,
  `idp`, later `litellm`); users (id, name, role, email, external id, password hash, `users.settings`: per-user
  sandbox overrides such as the docker host); sandbox backup records (`BackupRecordStore`, once in SQL; the images and
  zips they point to are not in the archive); global skills; per-user skills, plugin
  storage, project MCP trust.
- Opt-in `includeSecrets` (per-user tokens: LiteLLM keys, OAuth): encrypted with a passphrase given at backup time,
  never with the instance key. Wrong passphrase refuses the whole restore before any write.
- Opt-in `includeChats` via the chat store interfaces, separate `chats/` section so restore can skip it.
- Not included: workspaces/files (`plans/TODO.md`), login sessions, LiteLLM master key and provider keys (`${ENV_VAR}` reference
  name only).

Format: one `.zip`: `manifest.json` (format version, created at, app version, source store file/sql, sections, counts,
SHA-256 per entry) plus one JSON per section (`settings.json`, `roles.json`, `users.json`, `skills/...`,
`plugin-storage.json`, optional `secrets.enc`, optional `chats/`, optional `files/`). Written and read through the
repository interfaces. **Decided:** no porting between store kinds: an archive restores only into the store kind it was
taken from (file to file, SQL to SQL); a mismatch is refused in the dry run. Fixed entry names; reject `..` and
absolute entries (zip-slip).

Module
- **Decided:** the backup code lives in its own module, `web/jllm-web-backup` (archive writer/reader, manifest,
  sections, restore procedure, scheduler, admin API). It depends on `web/jllm-web-commons` (repository interfaces,
  `Gate`); the web app and the Spring starter wire it in. Only `MaintenanceState` and its `Gate` check stay in
  `web/jllm-web-commons`, because every request passes through them. Store-specific parts (SQL transaction, file
  temp-dir swap) are reached through small interfaces the SQL and file stores implement, so the module has no JDBC or
  file-store dependency.

Maintenance mode
- `MaintenanceState` in `web/jllm-web-commons`: `OFF`, `ENTERING` (draining), `ON`. Enforced centrally in `Gate`.
- Entering: chat runs and writes get `503` + `Retry-After` + JSON body; admin endpoints stay open (admin session).
  Running turns get `jllm.maintenance.drain-seconds` (default 60), then are cancelled; SSE streams get a final event;
  login page shows a message.
- In memory, mirrored to the store (SQL row / file marker) so a restart mid-restore comes back in maintenance.
  Multi-node SQL: nodes poll the stored flag. File store: single node.
- Left by an admin, or automatically after a successful restore (option). Never auto-leaves on failure.

Restore procedure
1. Upload (size cap); validate manifest, checksums, format version, section schemas; return a dry-run report (added,
   replaced, removed, conflicts such as the restoring admin's own user or missing `admin` role). Nothing written.
2. Admin confirms; maintenance enters and drains.
3. Automatic pre-restore backup to `jllm.backup.dir` (rollback point).
4. Apply per section. SQL: one transaction. Files: temp dir then atomic swap. Modes `replace` (default), `merge`
   (add/overwrite, no deletes).
5. Invariants before commit: `admin` role exists, at least one admin user, every user's role exists, provider names
   unique, `defaultProvider` exists. Failure: roll back (files: restore pre-restore backup).
6. Reload provider catalog and permission caches, revoke sessions of removed users, trigger LiteLLM key sync.
7. Leave maintenance (or stay, per option). Audit entry: who, when, archive checksum, result.

APIs (admin only, behind `Gate`)
- `POST /api/admin/backup` (sections, `includeChats`, `includeSecrets` + `passphrase`) streams the zip; optional
  scheduled backups (`jllm.backup.cron`, keep N).
- `GET /api/admin/backups`, `GET|DELETE /api/admin/backups/{id}`.
- `POST /api/admin/restore/validate` (upload or server id) -> dry-run report.
- `POST /api/admin/restore` (`mode`, `leaveMaintenance`) -> task id; `GET /api/admin/restore/{task}`.
- `GET|PUT /api/admin/maintenance`.

UI: "Backup and maintenance" tab beside `AdminPanel.js` in `jllm-web/src/main/resources/static/components`: backup
(section checkboxes, secrets toggle + passphrase), server backup list, upload + validate, restore with typed
confirmation and progress, maintenance banner for all users, manual toggle.

CLI
- `jllm-cli`: optional `/settings export|import <file>` for its own settings JSON only.
- Web jar subcommands (run without the HTTP server, honour the stored flag): `backup <file> [--include-chats]
  [--include-secrets --passphrase-env NAME]`, `restore <file> [--mode replace|merge] [--yes]`, `maintenance on|off`.

## Remaining tasks

Done: 1 (as a settings section), 2, 3, 4, 5, 6 (without the web jar subcommands), 7 (file and SQLite; SSE end not tested,
Windows/macOS not run). Open: the subcommands, a PostgreSQL/MySQL restore test, the items under "Not done" above.
