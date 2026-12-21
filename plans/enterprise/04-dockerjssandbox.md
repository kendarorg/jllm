# Plan: jllm-dockerjs — run_js inside the chat's Docker container

Status: the container `run_js` strategy is implemented and verified (`docker/sandbox`, `libs/plugins/jllm-dockerjs`).
Protocol: `libs/plugins/jllm-dockerjs/PROTOCOL.md`.
Run the Docker ITs with `mvn -Pdocker-it -pl libs/plugins/jllm-dockerjs -am verify`.

## Decisions (2026-12-11)
1. `stopUser` stays synchronous (probe timeout 10 s, failure cached 30 s).
2. In user scope the dedicated script container is shared by the user's chats and runs as the shared OS user `jsrunner` (run dirs per run id). Accepted.
3. The script image has no allow-list check (admin-only setting, digest warning, runner presence verified, fail closed). Accepted.
4. Docker ITs (`dockerjs-it`) run nightly and manually only, not on PRs.
5. Container-only `run_js` without GraalJS on the server is accepted.
6. Image delta of 245 MB over the base (above the 150 MB target) is accepted.
7. Deferred or pending, accepted: Linux (native), arm64 and macOS spike figures; AppArmor profile run; `IMAGE_DIGEST` (empty until an image is published); first run of the CI scan and digest checks.

## Deferred
- [ ] Spike figures for Linux native amd64, Linux arm64 and macOS: run `docker/sandbox/jsrunner/spike.sh`, record in `SPIKE.md`.
- [ ] AppArmor profile test on a native Linux host.
- [ ] Publish the image and fill `IMAGE_DIGEST`.
- [ ] First CI run of image-scan, digest check and `dockerjs-it` (nightly/manual workflow).
- [ ] Native-image run of the launcher rlimit test on Linux.
- [ ] Decide image-size reduction later (245 MB delta accepted).
