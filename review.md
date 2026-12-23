# JLLM Sandbox/Backup Security Review — Verified Findings & Fix Plan

Source review was pasted externally and verified against the actual codebase (`libs/core/jllm-harness-sandbox-docker/src/main/java/org/kendar/llm/harness/sandbox/...` — note: real sources live under `libs/core/...`, not `core/...`, which only holds build artifacts). All six findings below are **CONFIRMED** against code, with file:line citations.

## Findings (worst first)

### 1. A failed restore can end in an empty workspace — HIGH — **FIXED**
**Location:** `ContainerRegistry.create()`
- L616: `freshVolume = p.volume() == null || !volumeExists(ep, p.volume())`
- L665-669: `docker create ... -v p.volume():/workspace` — Docker creates the named volume at container-create time, before anything is uploaded.
- L697: `upload(c, p)` only runs when `freshVolume` is true.
- L699-702: `catch (IOException | RuntimeException e) { ep.removeContainer(p.name()); throw e; }` — on start/upload failure, only the container is removed; the volume is never cleaned up.

**Effect:** next attempt finds the volume already exists → `freshVolume=false` → upload is skipped entirely → user gets an empty/half-filled workspace with no error. The next backup then saves that empty state as the newest snapshot.

**Fix options:**
- a) In the L699-702 catch block, also call `ep.removeVolume(p.volume())` when `freshVolume` was true for this attempt — cheapest fix, discards a volume that was never validly restored.
- b) Write a marker file (e.g. `/workspace/.jllm/restored.ok`) only after `upload()` succeeds; change the `freshVolume` check to require the marker, not just volume existence.

Recommend (a) first — smaller change, no sandbox-agent.py changes needed.

**Applied:** option (a). The `catch` block in `create()` now also calls `ep.removeVolume(p.volume())` when `freshVolume` was true for the failed attempt, so a volume that was never validly restored is discarded instead of left behind for the next attempt to wrongly treat as already-populated.

---

### 2. Backups can exceed what can be restored — HIGH — **FIXED**
**Locations:**
- `HarnessConfig.java`: `DEFAULT_MAX_WORKSPACE_BYTES = 1024L*1024*1024` (1 GiB backup quota); default container memory `"512m"`.
- `sandbox-agent.py` L70: `MAX_UPLOAD = 256 * 1024 * 1024` — uploads over 256 MiB rejected with 413 before restore logic runs.
- `_body()` (L1017-1027) buffers the whole upload into a `bytes` object; `do_setup()` (L816-823) wraps it in `io.BytesIO(data)`.
- `do_backup()` (L732-754) builds the archive in a `SpooledTemporaryFile` but then does `tmp.seek(0); return tmp.read()` — loads the full archive into memory before returning.

**Effect:** a backup up to 1 GiB can succeed and have its container removed, after which every restore of it fails (413). Both directions also risk OOM inside a container capped at 512 MB by default.

**Fix:**
- Align the limits: either raise `MAX_UPLOAD` to match the 1 GiB quota, or lower the backup quota to 256 MiB — one number enforced both ways.
- Stream both directions instead of buffering: `do_backup()` should stream the zip to the response; `_body()`/`do_setup()` should stream the incoming upload to disk/extraction instead of buffering into memory.
- Guard rail: before removing a container whose backup exceeds the restore-side limit, keep the container instead (never strand a backup that can't be restored).

**Applied (limit alignment only):** the two limits were never actually wired to each other — `JLLM_MAX_UPLOAD` was a Python-side constant/env-only knob the Java harness never set, so raising `sandbox.docker.cleanup.maxWorkspaceBytes` (already configurable per role via the CLI/web settings path — `RoleSandbox.Cleanup` → `DockerSettings.CleanupSettings` → `HarnessConfig.Cleanup`, surfaced in `AdminApi`'s role-settings endpoint) only made the mismatch worse. `ContainerRegistry.create()` now passes `-e JLLM_MAX_UPLOAD=<n>` at `docker create` time, computed with `WorkspaceBackups.cap()` (now package-visible) — the same quota-plus-overhead formula already used to cap backup downloads. The accept-side and enforce-side limits now derive from the one configured value, at every call site, with no new setting to manage. No admin action needed for existing deployments: the env var is set on every container `create`, future and recreated alike.

`maxWorkspaceBytes`/`maxImageBytes` were configurable (per role via the web Administration UI, or by hand-editing `settings.json`) but **not** through `jllm-setup`'s "Global Docker cleanup" step — only `idleMinutes`/`retentionDays`/`keepImages` were. Added `maxWorkspaceMb`/`maxImageMb` fields there too (`StartGroup.get()`/`put()`, `setup-start.js`): shown and typed in MB for usability, stored as the same `sandbox.docker.cleanup.maxWorkspaceBytes`/`maxImageBytes` bytes fields everything else reads, `0` meaning no limit (consistent with the existing fields). `docs/guides/sandbox.md`'s cleanup table updated to match.

**Applied (streaming):** both directions of `sandbox-agent.py` no longer buffer the whole archive/upload as one `bytes` object:
- `do_backup()` now returns the built `SpooledTemporaryFile` and its size instead of `tmp.read()`-ing it into memory; a new handler method `_send_stream()` writes the (already-known) `Content-Length` and copies the file to the socket in 1 MiB chunks via `shutil.copyfileobj`, instead of `_send()`'s single `wfile.write(body)` of a fully materialized `bytes` object.
- A new `_body_to_spool()` (next to `_body()`, sharing its `Content-Length` validation via the extracted `_content_length()`) streams the incoming `POST /setup` body into a `SpooledTemporaryFile` (in-memory under 64 MiB, spilled to disk above it) in 1 MiB chunks, instead of `self.rfile.read(n)` into one `bytes` object. `do_setup()` now takes that seekable stream directly (`zipfile.ZipFile(stream)`) instead of wrapping pre-read `bytes` in `io.BytesIO`; per-entry extraction was already streamed (`shutil.copyfileobj`, unchanged).
- Both route handlers (`GET /backup`, `POST /setup`) `close()` their temporary file in a `finally` once the response is sent.
- `PUT /file` (`_body(MAX_UPLOAD)` → `write_file()`) was left as-is: out of this finding's scope (it was about backup/restore specifically) and a different shape of change, since `write_file`'s symlink-safety path needs the data as a value, not a stream.
- Added `test_backup_and_setup_round_trip_an_upload_over_one_read_chunk` (a payload bigger than the 1 MiB chunk size) to `test_sandbox_agent.py`; full Python suite (64 tests) and the Java module's test suite both pass.

---

### 3. Idle removal can delete new work — MEDIUM-HIGH — **FIXED**
**Location:** `ContainerRegistry.sweep()` (L910-917) and `reap()` (L1135-1169)
- `sweep()` checks `c.busy()` once; if false, calls `reap()`.
- `reap()`'s `backup-remove` path (L1140-1153): `Backup b = backup(c); ... remove(p); ... removeVolume(p);` — no re-check of activity between backup and removal, and no lock (unlike `acquire()`, which takes a lock via `locks.computeIfAbsent(slotKey)` at L355).

**Effect:** a user returning mid-backup (which, per finding 2, can take a while for a large workspace) can have their command killed and anything written since lost.

**Fix:**
- Take the same per-slot lock `acquire()` uses around the backup+remove sequence in `reap()`, so a concurrent `acquire()` and a reap can't interleave.
- Re-check `c.busy()`/last-activity timestamp immediately before `remove(p)`/`removeVolume(p)`, not just once at sweep-entry; abort the reap for that container this cycle if it became active.

**Applied:** `reap()` now runs under `synchronized (locks.computeIfAbsent(p.slotKey(), k -> new Object()))` — the same per-slot lock `acquire()` uses — so a concurrent `acquire()` of the same slot can no longer interleave with a reap. On entry it re-checks `containers.get(p.slotKey()) != c || c.busy()` and aborts (returns null, left for the next sweep pass) if the container became busy or was replaced since `sweep()`'s own check; for `backup-remove` specifically, that same check runs again right after `backup(c)` returns, since the backup is the long-running step the finding describes.

---

### 4. A temporary Docker error can bring back old files — MEDIUM — **FIXED**
**Location:** `volumeExists()` (L717-723):
```java
private static boolean volumeExists(DockerEndpoint ep, String volume) {
    try {
        return ep.run("volume", "inspect", volume).exitCode() == 0;
    } catch (IOException e) {
        return false;
    }
}
```
Any `IOException` (including a transient Docker failure) is treated identically to "volume does not exist," setting `freshVolume=true` and triggering `upload()` (L697), which unpacks the stored snapshot over the container's current files (`do_setup` has no "replace" semantics — it overwrites matching files without clearing first).

**Fix:** only a real "no such volume" result (specific exit code/stderr match) should mean "missing." Any other `IOException` should propagate (or surface via a tri-state result / dedicated exception) so callers abort the restore instead of guessing.

**Applied:** `volumeExists()` no longer catches `IOException` — it now declares `throws IOException` and lets a real exec/process failure propagate to its one caller (`create()`, which already declares `throws IOException`), instead of silently treating it as "volume does not exist."

---

### 5. Two JLLM installations can't safely share a Docker host — MEDIUM
**What "installation" means here:** a distinct JLLM deployment — e.g. a staging and a production instance, or two unrelated teams' instances — each with its own database of users/chats, each pointed (via `DOCKER_HOST`/`sandbox.docker.*`) at the *same* Docker daemon. Nothing in the container/volume naming or the sweep logic knows which installation it belongs to; everything is keyed only by chat id / user id, which are just opaque strings each installation assigns independently.

**Locations:**
- `ContainerRegistry.create()` labels (L617-643): `jllm=1`, `jllm.kind`, `jllm.owner`, `jllm.scope`, `jllm.config`, `jllm.project`, `jllm.path`, `jllm.user`, `jllm.slot`, `jllm.profile` — no installation/instance identifier anywhere in the label set. Confirmed via repo-wide grep for `installationId`/`instanceId` under `libs/core` — zero hits.
- `Placement.safe(id)` (`Placement.java:50-52`) — `id.matches("[A-Za-z0-9._-]{1,64}") ? id : hash(id).substring(0, 16)` — turns a chat/user id into a docker-name-safe string, but only as a function of that id. Two installations handing out the same id (e.g. both use sequential integer chat ids "1", "2", "3", or both derive the id from the same external auth system) produce the *identical* string.
- `RemoteExecSandboxExecutor.placement()` (L339-348) builds the actual container/volume names straight from that: `containerName(kind, "user-" + key)` and volume `"jllm-" + key` for user-scope; `containerName(kind, chatId)` for chat-scope. No installation component is mixed in anywhere in this call chain.
- Orphan sweep `sweepHost()` (L1240-1253) lists every container with `label=jllm.kind=web` on the host, reads back `jllm.owner`/`jllm.user`/`jllm.scope` from the labels, and calls `exists.test(id)` against *this* installation's own chat/user DB (`sweepOrphans`/`sweepOrphanUsers` take that `Predicate<String>` from the caller). It has no way to ask "does this container even belong to me?" — only "is this id known to me?".

**Effect — two concrete failure modes:**
1. **Silent collision / cross-tenant data access.** Installation A and installation B both run chat id `"42"` at some point (easy with small sequential ids, or shared SSO user ids in user-scope mode). Both compute the same `containerName(...)` and the same volume name. Whichever installation creates the container second either reuses the first one's already-running container (if `ContainerRegistry` finds a name match and treats it as "existing") or fails to `docker create` on a name conflict; in the volume case, "fresh volume" logic (see finding #1) can see B's chat land in a volume still populated with A's files. Either way, one installation's chat content can be read, overwritten, or served to the other installation's user.
2. **Cross-installation deletion.** Installation A's orphan sweep (`sweepOrphanUsers`, run periodically on the `WEB` kind) lists *every* `jllm.kind=web` container on the shared host — including B's — and checks each owner id against A's own user/chat table. Since B's ids are meaningless to A, `exists.test(id)` returns `false` for all of them, and A's sweep removes B's live, in-use containers (`ep.removeContainer(f[0])`) as if they were its own orphans. This isn't a hypothetical edge case — it is what the sweep is *designed* to do, run against a label set that two installations happen to share.

**Fix:** add a configured `installationId` (one per deployment, set once) to:
- (a) container labels at create time (`ContainerRegistry.create()`), e.g. `jllm.installation=<id>`;
- (b) the orphan-sweep filter (`sweepHost()`'s `docker ps --filter`), so it only ever lists/touches containers carrying this installation's id — a container from another installation is no longer visible to the sweep at all, regardless of what its owner id looks like;
- (c) the name/volume derivation (`Placement.safe`/`RemoteExecSandboxExecutor.placement()`), by mixing the installation id into the hashed/raw id before it becomes a container or volume name, so identical user/chat ids from different installations can never produce the same name.

**Where the id itself lives:** not in `HarnessConfig`/`HarnessSettings` (per-role config — one installation can run several roles, each with its own `settings.json`, all sharing one Docker host pool, so a per-role field couldn't guarantee one value installation-wide). It belongs as a `web.`-prefixed host-level section through `SettingsSink`, the same mechanism `DockerHostSettings` already uses for its allowlist (`SettingsSink.HOST_PREFIX + "dockerHosts"`, `libs/web/jllm-web-commons/.../DockerHostSettings.java:32`) — e.g. `web.installation`, admin-editable via `AdminApi`, read by `ContainerRegistry`/`RemoteExecSandboxExecutor` wherever they build labels, names or the sweep filter. Surface it in `jllm-setup` too (`StartGroup`/`setup-start.js`), the same place `maxWorkspaceMb`/`maxImageMb` were added for finding #2 — defaulted to a freshly generated id on a new install so no admin action is required there, but editable for an existing deployment that needs to join a host already serving another installation.

**Note:** this is a breaking rename for existing containers/volumes (today's names/labels don't carry the id, so old containers won't match new filters) — needs a migration/backfill step (re-label existing containers with the installation id on upgrade), not just a code change. Until fixed, document "one installation per Docker host" as a hard constraint, and treat orphan sweeps as unsafe to run against a shared host.

---

### 6. Deleting a user can report success with data left behind — MEDIUM — **FIXED**
**Locations:**
- `ContainerRegistry.dropUser()` (L1305-1364): Docker `reachable()`/`ps`/`rm` calls wrapped in `catch (IOException | RuntimeException e) { log.debug(...); removed.add("host ... unreachable, skipped"); }` (L1318-1321) — swallowed, never rethrown.
- `DockerEndpoint.removeContainer()` (L167-175) and `removeVolume()` (L190-195): both `catch (IOException ignored) { // already gone }` — any removal failure, not just "already gone," is silently dropped.
- `UserLifecycle.run()` (`libs/core/jllm-harness/.../UserLifecycle.java`, L147-173) **is** correctly designed: a step throwing a `RuntimeException` is recorded as failed and skips the later `ACCOUNT` phase (which deletes the user row). But the registered `"sandbox"` step is `box::dropUser`, and since `dropUser` never propagates Docker failures as exceptions, the step always "succeeds" — so `ACCOUNT` runs and the user row is deleted even when the Docker host was unreachable or volume removal failed.

**Fix:** stop swallowing in `dropUser()` — propagate a failure (throw, or return a checked result) when the host is unreachable or a removal call fails, so `UserLifecycle`'s existing fail-stop logic actually fires. In `DockerEndpoint`, only treat a specific "already gone" error as success; propagate everything else. This is the cleanest fix of the six — the orchestration layer is already correct, only the leaf methods lie about success.

**Applied:**
- `DockerEndpoint.removeContainer`/`removeVolume` now `throws IOException`: a clean exit or a "no such container/network/volume" result (matched in stderr) is still treated as success, but any other failure (real nonzero exit, timeout, or the process itself failing to start) is collected and thrown instead of silently dropped.
- `ContainerRegistry.dropUser()` keeps going through every host/container/volume/backup/snapshot/lease exactly as before (an unreachable host is still just logged and skipped, not a failure), but now collects genuine removal failures separately and, once everything has been attempted, throws a `RuntimeException` summarizing them if any occurred.
- `ContainerRegistry.remove(Placement)` and the `reap()` call sites, plus three call sites in `RemoteExecSandboxExecutor` (`deleteWorkDir`, `clean`, `close`), were updated for the new checked exception, each kept best-effort/non-aborting where that was already their behavior.
- `HarnessFactory`'s `"sandbox"` lifecycle step now wraps `docker.dropUser(...)` so a thrown `RuntimeException` still propagates into `UserLifecycle.run()` (marking the step failed and skipping the `ACCOUNT` phase, i.e. keeping the user row), while `tellNodes(cluster, u)` still runs via `finally` regardless of outcome.

---

## Fix sequencing

1. ~~**#1 and #4** — small, single-method changes. Do first.~~ **Fixed.**
2. ~~**#3** — reuse the existing per-slot lock; contained change to `reap()`.~~ **Fixed.**
3. ~~**#6** — stop swallowing errors in `dropUser()`/`DockerEndpoint`; lets existing `UserLifecycle` fail-stop logic work as designed.~~ **Fixed.**
4. ~~**#2** — limit alignment (`JLLM_MAX_UPLOAD` from `cleanup.maxWorkspaceBytes`, also now configurable in the setup wizard) and a streaming rewrite of both backup and restore paths in `sandbox-agent.py`.~~ **Fixed.**
5. **#5** — largest change (installation ID across labels, sweep filter, and name derivation) plus a migration/backfill step for existing containers/volumes. Until shipped, document "one installation per Docker host" as a hard operational constraint. **Open.**

**Status:** #1, #2, #3, #4 and #6 are fixed (compiled and covered by each touched module's test suite, including the existing sandbox/drop/lease-race tests and the sandbox daemon's own 64-test Python suite). Only #5 remains open — the missing installation identifier that lets two JLLM installations collide on a shared Docker host — and is why `backup-remove` should stay disabled until it lands.
