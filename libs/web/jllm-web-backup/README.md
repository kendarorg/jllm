# jllm-web-backup

Backup, restore and maintenance mode of the web host (E1). Framework-free service (`BackupService`, archive format,
sections, scheduler) plus the Spring controller and auto-configuration (`JllmBackupAutoConfiguration`); depends on
`jllm-web-commons`, where only `MaintenanceState` and its `Gate` check live. Everything goes through the repository
interfaces, so the file and SQL stores share the code; an archive restores only into the store kind it was taken from.

Settings, API, restore procedure, maintenance mode and the manual restore exercise:
[Backup and restore](../../../docs/enterprise/backup-and-restore.md).
