# Disaster recovery

The whole site is lost: every web node, the database, Redis, the snapshot store and the Docker host of the sandboxes.
It is rebuilt elsewhere from material kept off the site. This page lists that material, the two ways back, what each
loses, and the drill that closes acceptance criterion 12 ([Threat model and acceptance](threat-model-and-acceptance.md)).
A single-node restore onto a clean machine is the [manual restore exercise](backup-and-restore.md#manual-restore-exercise-acceptance-criterion-11)
(criterion 11); a lost node in a running cluster is the [multi-node test](open-test-recipes.md#multi-node-test)
(criterion 13).

## What must be off the site

| Material | Why | Without it |
|---|---|---|
| jllm backup archives (`jllm.backup.schedule` with chats, files and secrets), copied off the host | path B | path A only |
| The secrets passphrase (`jllm.backup.passphrase-env`) | opens `secrets.enc` and an encrypted archive | the archive restores without per-user tokens (users connect again); an encrypted archive does not open |
| A dump of the database (PostgreSQL `pg_dump -Fc`, MySQL `mysqldump`), on the database's own schedule | path A | path B only |
| A copy of the snapshot bucket or repository | path A with sandbox workspaces | path A starts workspaces empty |
| `JLLM_TOKEN_KEY` | path A: the stored tokens in the dump are encrypted with it | path A loses every stored token (users connect again); path B is not affected (tokens travel under the passphrase) |
| `JLLM_SNAPSHOT_KEY` (and `JLLM_SNAPSHOT_KEY_OLD`) | path A: the copied snapshots are encrypted with it | path A cannot read the copied snapshots; path B is not affected (the archive holds the newest snapshot in clear inside the archive, stored again under the new store's key) |
| Provider and LiteLLM keys, database and S3 credentials (the `${ENV}` values the settings name) | the settings hold variable names only | providers and the snapshot store do not answer until set |
| The image tag or digest of `jllm-web` and of the sandbox image | rebuild the same version | a different version may not read the archive or the schema |
| OIDC client registration and redirect URL, TLS material of remote Docker hosts, DNS | sign-in and sandboxes | set again by hand |

Keep the keys and the passphrase apart from the archives and dumps: one stolen location must not open the other.

## Recovery point and time

Write the targets in the pilot file ([pilot template](pilot_template.md)).

- **Recovery point (RPO)**: the age of the newest off-site copy at the moment of loss: the interval of
  `jllm.backup.schedule` (path B) or of the database dump (path A), plus the delay of the off-site copy. Chats and files
  since then are lost.
- **Recovery time (RTO)**: from empty machines to users signed in. The drill below measures both paths on test data;
  scale by the archive size (`archiveBytes` in the report) for a real site.

## Path A: the database dump

For a site whose database is backed up anyway. Keeps everything the database holds, sign-in sessions included.

1. New PostgreSQL (or MySQL), Redis, snapshot store and Docker host. Load the dump into the empty database
   (`pg_restore --no-owner -d jllm jllm.pgdump`) **before** a node starts (a node on an empty database creates the schema).
2. Load the copy of the snapshot bucket into the new store, at the same prefix.
3. Start the nodes with the same image, the same `JLLM_TOKEN_KEY` and `JLLM_SNAPSHOT_KEY`, and the `${ENV}` values.
4. Check: sign in as an administrator and a user; roles, chats and a sandbox workspace are there.

Lost: what the dump did not hold. Redis holds nothing to recover (leases and signals rebuild themselves).

## Path B: the jllm archive

Needs nothing but the archive, the passphrase and the image; works into any database of the same store kind (`sql` or
`file`).

1. New database (empty), Redis, snapshot store and Docker host; start the nodes with the same image (new keys work too).
2. Sign in as the bootstrap administrator; set the snapshot store (Administration, Snapshots) so the workspaces restore
   into it.
3. Administration, Backup and maintenance: upload the archive, validate with the passphrase, restore in mode `replace`
   ([Backup and restore](backup-and-restore.md#restore-procedure)).
4. Check: sign in with the old passwords; roles, chats, files; a sandbox chat starts its container from the restored
   snapshot; a second dry run of the same archive changes nothing.

Lost: sign-in sessions, audit records (they have their own sink), older workspace snapshots, committed sandbox images
(see [what is in a backup](backup-and-restore.md#what-is-in-a-backup)).

## The drill (acceptance criterion 12)

`test/stack/dr_drill.py` (TEST ONLY, standard-library Python, offline `fake` model) runs it end to end on the services
of the multi-node test (do not run both at once):

```
py test/stack/dr_drill.py [--build] [--keep] [--docker-host URL] [--report FILE]
```

1. A two-node site on PostgreSQL, Redis, MinIO and the Docker host gets a role with a docker sandbox, a user with a
   password, a chat whose message holds a random marker, and the marker in a file of the chat's sandbox workspace
   (step snapshot in MinIO).
2. Off-site folder: the backup archive (chats, files, secrets, under a passphrase), a `pg_dump`, the keys.
3. Disaster: the nodes killed, the services removed with their data, the user's sandbox containers and volumes removed.
4. Path A: new services, the dump loaded, new nodes; the administrator and the user sign in with their old passwords,
   the role and the chat are back.
5. Disaster again. Path B: new services and nodes on an empty store, the archive validated and restored over the API;
   sign-ins, role and chat checked, a new container of the chat reads the marker file from the restored snapshot, a
   second dry run changes nothing.

`--report FILE` writes the JSON evidence (commit, jar SHA-256, every check with its time, `pathARecoverySeconds`,
`pathBRecoverySeconds`, `archiveBytes`). The workflow `.github/workflows/cluster-drills.yml` runs it on every release
tag and on demand.

Not covered by the script, so done by hand once per pilot and recorded in the pilot file: the off-site copies really
exist where the runbook says (fetch them from there, not from the test folder), DNS and the OIDC redirect moved to the
new site, the snapshot bucket copy of path A, a MySQL dump, and the people: who declares the disaster, who holds the
keys, who is told.

Criterion 12 is met when the drill report of the release build passes and the manual part is recorded with date, who
and the measured recovery time.
