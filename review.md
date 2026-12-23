# JLLM Sandbox/Backup Security Review — Verified Findings & Fix Plan

Source review was pasted externally and verified against the actual codebase (`libs/core/jllm-harness-sandbox-docker/src/main/java/org/kendar/llm/harness/sandbox/...` — note: real sources live under `libs/core/...`, not `core/...`, which only holds build artifacts). All six findings below are **CONFIRMED** against code, with file:line citations.

## Findings (worst first)

### 1. A failed restore can end in an empty workspace — HIGH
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

---

### 2. Backups can exceed what can be restored — HIGH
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

---

### 3. Idle removal can delete new work — MEDIUM-HIGH
**Location:** `ContainerRegistry.sweep()` (L910-917) and `reap()` (L1135-1169)
- `sweep()` checks `c.busy()` once; if false, calls `reap()`.
- `reap()`'s `backup-remove` path (L1140-1153): `Backup b = backup(c); ... remove(p); ... removeVolume(p);` — no re-check of activity between backup and removal, and no lock (unlike `acquire()`, which takes a lock via `locks.computeIfAbsent(slotKey)` at L355).

**Effect:** a user returning mid-backup (which, per finding 2, can take a while for a large workspace) can have their command killed and anything written since lost.

**Fix:**
- Take the same per-slot lock `acquire()` uses around the backup+remove sequence in `reap()`, so a concurrent `acquire()` and a reap can't interleave.
- Re-check `c.busy()`/last-activity timestamp immediately before `remove(p)`/`removeVolume(p)`, not just once at sweep-entry; abort the reap for that container this cycle if it became active.

---

### 4. A temporary Docker error can bring back old files — MEDIUM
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

---

### 5. Two JLLM installations can't safely share a Docker host — MEDIUM
**Locations:**
- `ContainerRegistry.create()` labels (L617-643): `jllm=1`, `jllm.kind`, `jllm.owner`, `jllm.scope`, `jllm.config`, `jllm.project`, `jllm.path`, `jllm.user`, `jllm.slot`, `jllm.profile` — no installation/instance identifier. Confirmed via repo-wide grep for `installationId`/`instanceId` under `libs/core` — zero hits.
- Orphan sweep `sweepHost()` (L1222-1253) filters on `label=jllm.kind=web` plus a local-DB existence check; a container belonging to a different installation is indistinguishable from a true orphan and gets removed (`ep.removeContainer(f[0])`, L1245).
- `RemoteExecSandboxExecutor.java` (L341-349) derives container/volume names via `Placement.safe(id)` (SHA-256 hash of the ID) with no installation component — same user ID across installations collides on name.

**Fix:** add a configured `installationId` to (a) container labels at create time, (b) the orphan-sweep filter so it only ever touches this installation's containers, (c) the name/volume derivation so identical user/chat IDs across installations never collide.

**Note:** this is a breaking rename for existing containers/volumes — needs a migration/backfill step, not just a code change. Until fixed, document "one installation per Docker host" as a hard constraint.

---

### 6. Deleting a user can report success with data left behind — MEDIUM
**Locations:**
- `ContainerRegistry.dropUser()` (L1305-1364): Docker `reachable()`/`ps`/`rm` calls wrapped in `catch (IOException | RuntimeException e) { log.debug(...); removed.add("host ... unreachable, skipped"); }` (L1318-1321) — swallowed, never rethrown.
- `DockerEndpoint.removeContainer()` (L167-175) and `removeVolume()` (L190-195): both `catch (IOException ignored) { // already gone }` — any removal failure, not just "already gone," is silently dropped.
- `UserLifecycle.run()` (`libs/core/jllm-harness/.../UserLifecycle.java`, L147-173) **is** correctly designed: a step throwing a `RuntimeException` is recorded as failed and skips the later `ACCOUNT` phase (which deletes the user row). But the registered `"sandbox"` step is `box::dropUser`, and since `dropUser` never propagates Docker failures as exceptions, the step always "succeeds" — so `ACCOUNT` runs and the user row is deleted even when the Docker host was unreachable or volume removal failed.

**Fix:** stop swallowing in `dropUser()` — propagate a failure (throw, or return a checked result) when the host is unreachable or a removal call fails, so `UserLifecycle`'s existing fail-stop logic actually fires. In `DockerEndpoint`, only treat a specific "already gone" error as success; propagate everything else. This is the cleanest fix of the six — the orchestration layer is already correct, only the leaf methods lie about success.

---

## Fix sequencing

1. **#1 and #4** — small, single-method changes. Do first.
2. **#3** — reuse the existing per-slot lock; contained change to `reap()`.
3. **#6** — stop swallowing errors in `dropUser()`/`DockerEndpoint`; lets existing `UserLifecycle` fail-stop logic work as designed.
4. **#2** — streaming rewrite on both backup and restore paths in `sandbox-agent.py`; touches more code, deserves its own review pass.
5. **#5** — largest change (installation ID across labels, sweep filter, and name derivation) plus a migration/backfill step for existing containers/volumes. Until shipped, document "one installation per Docker host" as a hard operational constraint.

**Recommendation:** keep `backup-remove` disabled until #1-#3 land, since #2 and #3 both interact directly with the empty-workspace failure mode in #1.
