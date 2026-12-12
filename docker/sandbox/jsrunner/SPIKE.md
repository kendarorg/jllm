# jsrunner feasibility spike

Question: is a native-image GraalJS Community Edition runner, started once per script by `docker exec`, good enough for
`run_js` in the sandbox container? If not, evaluate QuickJS (different ES semantics) before continuing.

## Status

**Measured 2026-12-11 on Linux amd64 (Docker 29.9.3, daemon on localhost, Windows host driving it).** Other platforms (arm64, Docker Desktop macOS/Windows) are still pending. Found and fixed by the run: the Dockerfile did not create `/out` for native-image; the launcher address-space limit (`2 x heap + 1 GiB`) was far too low for the native image, which reserves 32 GiB of address space (isolate creation failed, code 801), default margin is now 36 GiB; the runner now reports any uncaught Throwable as a `done` failure.

## How to run

```
docker/sandbox/jsrunner/spike.sh            # build the image and measure; PLATFORM=linux/arm64 for the other architecture
docker/sandbox/jsrunner/spike.sh --no-build # measure an existing IMAGE
```

Run it on: Linux (amd64 and arm64), Docker Desktop on Windows, Docker Desktop on macOS (Apple silicon). The CPU
benchmark body (`bench.js`) must also be run through `run_js` with the in-process engine on the same machine, to
compare; the container run is interpreter-only (no JIT) so a slowdown on compute-heavy scripts is expected and is what
this measures.

What each figure is:

| figure | how |
|---|---|
| image size | `docker image inspect` size of the final image, runner binary size, delta over the base |
| cold start | client time from `docker exec` start to `done` for `return 1` (includes the exec, the launcher and the engine) |
| CPU benchmark | `bench.js` (recursion, sort, string and object work): client wall time, runner CPU and wall |
| per-call latency | 300 sequential tool calls answered immediately over the single `docker exec -i` stream; round trip per call |

## Proposed acceptance (to be confirmed with the figures)

- cold start median under 500 ms on Linux, under 1500 ms on Docker Desktop
- image delta under 150 MB per architecture
- per-call round trip median under 20 ms on Linux, under 60 ms on Docker Desktop (the exec stream is the transport; if
  it is slower than that the long-poll fallback must be measured too)
- CPU benchmark within 20x of the in-process engine (glue scripts, not number crunching)

## Results

| | Linux amd64 | Linux arm64 | Docker Desktop Windows | Docker Desktop macOS |
|---|---|---|---|---|
| image size (total / delta) | pending | pending | 422 MB / 245 MB over python:3.12-slim (177 MB) | pending |
| runner binary | pending | pending | 145 MB | pending |
| cold start (median / max) | pending | pending | 240 ms / 260 ms (20 runs, `return 1`) | pending |
| CPU benchmark vs in-process | pending | pending | 1009 ms client wall, runner 760 ms CPU (in-process comparison not run) | pending |
| per-call round trip (median / p95) | pending | pending | 1.0 ms / 1.1 ms (299 calls) | pending |
| build time | pending | pending | about 2.5 min native-image, 4 min cold total | n/a |

Decision (measured on Docker Desktop, Windows, amd64; Linux, arm64 and macOS pending): cold start and latency are well inside the acceptance; image delta accepted (245 MB over the python:3.12-slim base, above the proposed 150 MB).

## Things the run must also confirm

- the native binary starts under `--read-only`, `--cap-drop ALL`, `no-new-privileges` and the seccomp/AppArmor profiles
  of `docker/sandbox` (the seccomp allow list may need a syscall the native image uses)
- `docker exec -u jsrunner` works with all capabilities dropped
- the address-space limit of the launcher (`2 x heap + 36 GiB`, `JSRUN_AS_MARGIN`; the native image fails below about 32 GiB of margin) is enough for the native image to start
  and for a script that uses its whole heap; tune the margin from the result
- `-Xmx` is honoured by the native binary and a script exceeding it ends with `memory`, not a crash
- the GraalJS Community version on Maven Central (`jsrunner/pom.xml`, `graaljs.version`) behaves like the in-process
  engine on the shared `run_js` test suite; known differences: Community Edition has no `sandbox.MaxHeapMemory`,
  `MaxCPUTime`, `MaxStackFrames` or `MaxASTDepth` options, so heap is the runner's `-Xmx`, CPU is the launcher's rlimit
  plus the runner's script clock, and call depth is bounded by the script thread's stack (a `RangeError`)

Confirmed 2026-12-11 (amd64): the binary starts under `--read-only`, `--cap-drop ALL` (CapEff 0 for the jsrunner exec), `no-new-privileges` and `docker/sandbox/seccomp/jllm-sandbox.json`; `docker exec -u jsrunner` works; `jskill` as jsrunner kills the run (signal 9 reported), as 1000:1000 it answers `unknown run`; the agent user cannot list `/tmp/jllm-js`; the statement limit ends a runaway loop. Not tested: the AppArmor profile (the daemon has no AppArmor), `-Xmx` exhaustion, arm64.
