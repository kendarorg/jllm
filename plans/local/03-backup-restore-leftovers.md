# Backup and restore leftovers

Backup/restore works (module `web/jllm-web-backup`).

- [x] Restore test on PostgreSQL and MySQL (Testcontainers, `PostgresBackupRestoreTest`, `MysqlBackupRestoreTest`; reuse `BackupRestoreTest`).
- [x] LiteLLM key sync after a restore (best effort, in the restore result).
- [x] Web jar subcommands `backup`, `restore`, `maintenance`.
- [x] CLI `/settings export|import`: the CLI has a settings file sink (`~/.jllm/settings.json`), so it is implemented over it; no admin store, no backup or restore in the CLI.
- [x] Backup of sub-agent run logs and state documents (section `chat-state`, with chats). Mnemonic decisions: not backed up, a cache of the context strategy (documented).
