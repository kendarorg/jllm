# Backup, restore and maintenance mode

The `jllm-web-backup` module (`libs/web/jllm-web-backup`, in the web jar) backs up and restores a web installation and
provides the maintenance mode. Admin only. Web only: the CLI has no admin store (its settings file has `/settings export|import`, below).

## What is in a backup

One `.zip` with a `manifest.json` (format version, time, who, app version, **store kind**, sections, counts, SHA-256 of
every entry) written last, and fixed entry names.

| Section (entry) | Content | Default |
|---|---|---|
| `settings` (`settings.json`, `agents.json`, `instructions.json`) | the global settings document (providers, `defaultProvider`, tools, MCP and REST sources, permissions), the stored settings sections (incl. `web.roleMapping`), agents, system, global, role and user instructions | yes |
| `roles` (`roles.json`) | every role with its tools, approval, permissions and free `settings` (also keys this version does not know) | yes |
| `users` (`users.json`) | id, name, role, email, external id, password hash, credentials (`env:` references), disabled tools and skills, `settings`, limits, flow tool switches, expiry | yes |
| `skills` (`skills/...`) | global and per-user skills | yes |
| `plugin-storage` (`plugin-storage.json`) | every plugin's documents (flows and runs of the workflows plugin included) | yes |
| `secrets` (`secrets.enc`) | per-user and shared tokens (LiteLLM keys, OAuth), AES-256-GCM under a key derived from a **passphrase given at backup time**, never the instance key | opt-in `includeSecrets` |
| `chats` (`chats/<id>/...`) | chats and their message logs | opt-in `includeChats` |
| `chat-state` (`chat-state/<id>/runs.json`, `chat-state/<id>/state/<name>.json`) | the sub-agent run log of each chat and its state documents (tool grants, todo lists); restored onto the chats that exist | with `includeChats` |
| `files` (`files/chats/<id>/...`, `files/sandbox/...`) | workspaces and uploaded files of every chat (streamed; never the internal `.jllm` folder, never a symbolic link), and the Docker sandbox workspaces: the backup of each running container is triggered, then the newest workspace snapshot of every owner is added (restored into the snapshot store in force). The `docker commit` images of the sandboxes are not in the archive: a restored owner's record names no image, so its next container starts from the restored snapshot; images it had on the docker host are pruned at its next backup (`cleanup.keepImages`) or removed when the backup expires | opt-in `includeFiles` |

**Whole-archive encryption (opt-in `encryptArchive`, needs the passphrase).** The sections above stay as listed, but the
whole `.zip` is wrapped in AES-256-GCM, so chats, files and the manifest are unreadable without the passphrase. It is the
same PBKDF2-HMAC-SHA256 key derivation (210000 rounds, random 16-byte salt) as `secrets.enc`, applied to 64 KiB chunks
(streamed, any size) with a versioned header (`JLA1`), a per-chunk nonce and the final-chunk flag authenticated, so a
modified, reordered, dropped or truncated chunk is refused. An encrypted archive does not start with `PK`; restore
detects it by its header and always needs the passphrase. A wrong passphrase or a modified archive is refused in the dry run,
and the decrypted copy used for the check is deleted: nothing is restored. The default is unchanged (only `secrets.enc`
is encrypted). Lost passphrase: the archive cannot be opened.

Not included: sign-in sessions, the LiteLLM master key and provider keys (settings hold `${ENV_VAR}` names only),
`JLLM_TOKEN_KEY`, audit records (they have their own retention and export), the mnemonic context decisions (a cache of the context strategy, not user data: the chat log is intact and the strategy starts over from the full history), committed Docker images,
the Docker volumes themselves (only what the newest workspace snapshot holds), and the older workspace snapshots
(the snapshot store has its own retention; back up its bucket, repository or folder with its own tools). Keep `JLLM_TOKEN_KEY` and the secrets
passphrase apart from the backups.

**No porting between store kinds.** The manifest records `file` or `sql`; an archive restores only into the same kind.
A mismatch is refused in the dry run. (SQLite, PostgreSQL and MySQL are all `sql`; the restore goes through the
repository interfaces, not SQL dumps.)

## Command line

The web jar has three subcommands, thin wrappers over the same service as the admin API. They open the stores named by the
usual properties (`--jllm.store=sql`, `--jllm.sql.url=...`, `--jllm.webauth-dir=...`), without the public port or the
backup schedule. For a file or SQLite store stop the server first; a PostgreSQL or MySQL store can be shared with a
running node (use maintenance).

```
jllm-web backup FILE [--include-chats] [--include-files] [--include-secrets] [--encrypt-archive] [PASSPHRASE]
jllm-web restore FILE [--mode replace|merge] [--skip SECTION[,SECTION]] [--leave-maintenance] [--validate-only] [PASSPHRASE]
jllm-web maintenance on|off [--message TEXT]
```

`PASSPHRASE` is `--passphrase-env NAME` (an environment variable) or `--passphrase-stdin` (first line of stdin); a
passphrase on the command line is refused. `restore` validates first (errors refuse it, warnings are printed). Exit code
0 on success, 1 on failure (refused archive, failed or rolled back restore), 2 on a usage error. The maintenance flag is
stored with the settings, so a running node follows it per `jllm.maintenance.poll-seconds`.

The command line client (`jllm-cli`) has no admin store, so no backup or restore. It has `/settings export <file>` and
`/settings import <file>`: the sections of the user's `~/.jllm/settings.json` to and from a JSON file (an import replaces
the sections it holds and reloads the providers; secrets are `env:NAME` references, never values).

## Settings

| Property | Default | Meaning |
|---|---|---|
| `jllm.backup.dir` | `<jllm.webauth-dir>/backups` | where server backups, uploads and rollback points are kept; mount it on a volume of its own |
| `jllm.backup.keep` | `7` | backups kept of each kind (`backup-*` and `pre-restore-*`), oldest removed; `0` keeps all |
| `jllm.backup.schedule` | empty (off) | Spring cron (second minute hour day-of-month month day-of-week, server time), e.g. `0 30 2 * * *` |
| `jllm.backup.include-chats`, `include-files` | `false` | what the scheduled backups include |
| `jllm.backup.include-secrets` + `jllm.backup.passphrase-env` | `false` | scheduled backups with secrets read the passphrase from that environment variable (8+ characters); the start fails if it is missing |
| `jllm.backup.encrypt-archive` | `false` | scheduled backups encrypt the whole archive; the passphrase comes from `jllm.backup.passphrase-env` as above |
| `jllm.backup.max-upload-bytes` | 4 GiB | cap of an uploaded archive |
| `jllm.maintenance.drain-seconds` | `60` | running turns get this long before they are cancelled |
| `jllm.maintenance.poll-seconds` | `0` | re-read the stored maintenance flag every N seconds: the fallback for several nodes when the settings signal of `jllm.cluster=redis` is missed (Redis down), and the only way with `jllm.cluster=memory` |

## Admin API (all under `/api/admin`, admin only)

- `POST /backup` `{sections?, includeChats, includeFiles, includeSecrets, encryptArchive, passphrase}`: streams the zip (`jllm-backup.zip.enc` when `encryptArchive`; the passphrase is then 8+ characters, else 400).
  `POST /backups` (same body) writes it to `jllm.backup.dir` and answers its entry (201).
- `GET /backups`, `GET /backups/{id}` (download), `DELETE /backups/{id}`.
- `POST /restore/validate`: dry run of a server backup (`?source=<id>`) or of an uploaded zip (the request body);
  `?mode=replace|merge&skip=chats&skip=files`; passphrase in the `X-Backup-Passphrase` header. An encrypted archive answers `report.encrypted: true`; without or with a wrong passphrase `ok` is false with an error naming the passphrase. Nothing is written. The
  report lists errors (the restore would be refused), warnings, per section what would be added, replaced, removed, the
  size of the files, the archive SHA-256.
- `POST /restore` `{source, mode, leaveMaintenance, passphrase, skip, confirm:"RESTORE"}`: 202 and a task;
  `GET /restore/{task}` polls it (`RUNNING`, `DONE`, `ROLLED_BACK`, `ROLLBACK_FAILED`, `FAILED`).
- `GET|PUT /maintenance` `{mode:"on"|"off", message}`; `GET /api/maintenance` (public) shows the state and message.

UI: Administration, **Backup and maintenance**: backup options, the whole-archive encryption checkbox (shares the passphrase field), a passphrase field for restore (also for encrypted archives), the server backups, upload and validate, restore with
typed confirmation and progress, the maintenance switch. All users see a banner while maintenance is on.
Every call raises an `AUDIT` event: `backup.create`, `backup.delete`, `restore.validate`, `restore.start`,
`restore.done`, `restore.failed`, `maintenance.enter`, `maintenance.on`, `maintenance.off`, with who, when and the
archive checksum.

## Maintenance mode

`OFF`, `ENTERING` (draining), `ON`. While it is not `OFF`: every request of a non-administrator is answered `503` with
`Retry-After: 30` and `{"error":"maintenance","retryAfter":30}` (the sign-in page and `/api/maintenance` stay open so the
message shows), administrators are served, and `/api/health/ready` answers `503 not-ready` (the readiness result is cached
for 5 seconds), so a load balancer takes the node out. Entering waits `jllm.maintenance.drain-seconds` for running
turns, then cancels them. The flag is mirrored to the settings store (section `web.maintenance`), so a restart in the
middle of a restore comes back in maintenance. It never leaves by itself: an administrator leaves it, or a successful
restore does when asked. Several nodes: with `jllm.cluster=redis` the flag reaches every node at once (settings signal), the drain cancels the running turns of every node, and one restore at a time runs over the cluster; `jllm.maintenance.poll-seconds` is the fallback. Not done: a final SSE event to open streams
(the stream ends with the cancelled turn).

## Restore procedure

1. **Validate** (dry run): archive readable, format version, every checksum, store kind, sections parse, the secrets open
   with the passphrase, and the invariants of the resulting state: an `admin` role, an admin user, every user's role
   exists, provider names unique, `defaultProvider` defined. A warning names the case where your own user is not in the
   archive.
2. Typed confirmation; maintenance is entered and drained.
3. **Pre-restore backup** of the sections the archive holds into `jllm.backup.dir` (`pre-restore-*.zip`): the rollback point.
4. Apply: settings, roles, users, skills, plugin storage, secrets, chats, files; then roles no user needs are removed.
   `replace` (default): the archive is the truth for the sections it holds, what it does not hold is removed (users, roles,
   skills, documents, chats, and the files of the chats it holds). `merge`: add and overwrite, no deletes.
5. Check the invariants on the instance; reload the provider catalog and default provider; sessions of removed users are
   revoked. When LiteLLM is configured and a provider is flagged `provisioned`, the per-user keys are then synced as the admin
   sync does (`POST /api/admin/litellm/sync`), best effort per user: the task carries `litellm` (users, created, updated,
   `failed` per user, or `skipped` / `error`), and a failure never fails the restore (the key then follows the next sign-in or the admin sync).
6. Leave maintenance (option). On any failure the rollback point is applied and the node **stays in maintenance**.

The stores are written section by section, not in one transaction: the rollback point, not an atomic swap, is the
safety net. Restore on a quiet instance, with the maintenance mode on, and keep the pre-restore backup until the result
is checked.

## Manual restore exercise (acceptance criterion 11)

Run before the pilot goes live and after any change of store kind, image or backup settings. Record the date, who, the
times and the result in the pilot file ([pilot template](pilot_template.md)). It restores onto a **clean machine** of the
same store kind (the compose example of [deployment](deployment.md) with an empty volume and the same image tag).

Prepare (production side)
1. Note the image tag, `jllm.store`, and that `JLLM_TOKEN_KEY` and the secrets passphrase are stored apart from the backups.
2. Make sure the instance holds something checkable: at least one non-admin user with a known password, a role with
   custom limits, a skill, a chat with a message, an uploaded file, and (if used) a Docker sandbox workspace.
   Write down: user count, role count, the text of the chat, the file name and its SHA-256.
3. Administration, Backup and maintenance: take a backup with **chats, files and secrets** (passphrase of 8+ characters), download it.
   Start the stopwatch for the *backup time*. Note the size. Check the log for `AUDIT backup.create`.
4. Confirm the scheduled backup exists (`jllm.backup.schedule`) and that `GET /api/admin/backups` lists recent files; copy the
   latest `backup-*.zip` to storage outside the host (the exercise must not depend on the production disk).

Restore (clean machine)
5. Start the same image with an empty data volume and the same `jllm.store` kind (PostgreSQL: a new empty database). Sign in
   with the bootstrap admin (the default password gate applies: change it).
6. Administration, Backup and maintenance: upload the archive and press validate. Expected: store kind matches, no errors,
   the sections and the size of the files are listed. Also try the wrong passphrase (expect the refusal), and an
   archive of the other store kind if you have one (expect the refusal).
7. Restore (mode `replace`), type `RESTORE`. Start the stopwatch for the *restore time*. While it runs:
   `GET /api/health/ready` answers 503, a non-admin user gets 503.
8. Expected: task `DONE`, maintenance left, `pre-restore-*.zip` listed, audit records `restore.start` and `restore.done`.

Verify
9. Sign in as the **production admin password** and as the non-admin user with their known password.
10. Counts of users and roles equal the notes; the role's custom limits are present; the skill is there.
11. Open the chat: the messages are the same. Open Files: the uploaded file's SHA-256 equals the note. Docker sandbox: start a
    chat of a docker role and check its workspace files came back (they restore from the newest snapshot).
12. Run the dry run again against the same archive: every section must say added 0, replaced 0, removed 0.
13. Models: check `GET /api/admin/health` (provider check up). Per-user secrets: a user connected to a provider can use it
    without signing in again (secrets restored).
14. Leave the clean machine as the proof of restore time, or tear it down. Remove the archive copy if it holds secrets.

Pass: all of 6 to 13 as expected, restore time within the agreed recovery time (write it in the pilot file). Anything
else: file it as a bug with the task JSON (`GET /api/admin/restore/{task}`) and the log. Not covered by this exercise: loss
of `JLLM_TOKEN_KEY`, a database server failure (use the database's own backup for that), a multi-node restore: those
are in [Disaster recovery](disaster-recovery.md).

## Automated tests and what they do not cover

`BackupRestoreTest` (file and SQLite): a populated instance is backed up through the API and restored into an empty one,
compared item by item and by a second dry run; refusals (wrong passphrase, corrupted archive, store kind mismatch,
missing confirmation) leave the target unchanged; a restore that fails after writing a section is undone from the
rollback point and the node stays in maintenance. A restore over changes made after the backup (users, roles, skills,
settings, plugin storage, provider tokens, chats and files deleted, edited and added) brings back the backed-up data in
mode `replace`, removes what was added, and a new backup has the same checksum for every entry as the first one (the
encrypted secrets entry is compared by the dry run instead). `PostgresBackupRestoreTest` and `MysqlBackupRestoreTest`
run all of these scenarios (round trip, restore over changes, refusals, rollback after a failure) on a real PostgreSQL
and MySQL in Testcontainers, a database each for source and target. They are part of the normal build and run wherever
a Docker daemon answers (CI included); without one they are skipped. `BackupLiteLlmSyncTest`: the key sync after a restore, including a failing proxy. `BackupCliTest`:
the subcommands, passphrase sources, exit codes. `MaintenanceWebTest`: 503, administrators served, not ready, survives a
restart, anonymous and non-admin access. `ArchiveTest`, `MaintenanceStateTest`: archive format, zip-slip, checksums,
secrets encryption, the gate. The [disaster recovery drill](disaster-recovery.md) (`test/stack/dr_drill.py`) restores
an archive onto a new two-node site on PostgreSQL with a real Docker daemon and an S3 snapshot store, and checks the
sandbox workspace file in a new container and a second dry run with no change. Not covered: a restore under load with
running turns.
