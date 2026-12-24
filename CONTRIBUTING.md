# Contributing

## Commit messages

Commit messages follow [Conventional Commits](https://www.conventionalcommits.org/en/v1.0.0/). This is a convention
for people and agents to follow; nothing in the repository enforces it.

```
<type>(<optional scope>): <subject>

<optional body>

<optional footers>
```

- **type**: one of `feat`, `fix`, `docs`, `refactor`, `perf`, `test`, `build`, `ci`, `chore`, `revert`.
- **scope** (optional): the module or area, for example `harness`, `cli`, `web`, `js`, `fs`, `eval`, `docs`.
- **subject**: imperative mood, lower case, no trailing period, about 72 characters at most. It says what the change
  does. Placeholder subjects (`wip`, `fix`, `update`, `changes`, `Caluding`, ...) are not acceptable.
- **body** (optional): why the change was made and anything a reviewer must know, wrapped at about 100 characters.
- **breaking changes**: add `!` after the type or scope (`feat(harness)!: ...`) and a `BREAKING CHANGE:` footer
  describing what callers must change.
- **footers**: issue references (`Refs #12`, `Closes #12`) and trailers such as `Co-Authored-By:`.

Examples:

```
feat(fs): refuse hard links to files owned by another user
fix(cli): print the work dir when --external-links is invalid
docs: replace the per-user credentials claim in the JVM landscape page
refactor(harness)!: remove the compatibility overloads of the tool providers
```

## Exceptions

Extend `org.kendar.llm.harness.error.HarnessException`, never `RuntimeException`. If the exception must keep a JDK
parent (`IOException`, `IllegalArgumentException`, `IllegalStateException`, checked `Exception`) because callers catch
it by that type, keep the parent and add `implements HarnessFailure`. A test in `jllm-harness`, `jllm-web-commons`,
`jllm-web` and `jllm-workflow-web` fails on a direct `RuntimeException` subclass or an unmarked direct `Exception`
subclass. Use `IllegalArgumentException`/`IllegalStateException` for programming errors.

## Building and testing

See the [README](README.md). Tests that need a model or Docker are separate from the default build; the evaluation
modules only build with the `eval` Maven profile ([jllm-eval](eval/jllm-eval/README.md)); evaluations and benchmarks
are run from [jllm-eval-runner](wizards/jllm-eval-runner/README.md).

## Building: JDK

The build needs JDK 21 or newer, and Maven must run on it (`mvn -v` shows the Java it uses; the build stops at once with a
message otherwise). Maven starts the `java` of `JAVA_HOME`, or `java.exe` from the `PATH`, so a version manager that only
shims `java` (jenv's `java.bat`) is not seen: set `JAVA_HOME` instead.

```
export JAVA_HOME=<path of a JDK 21+>       # PowerShell: $env:JAVA_HOME = "<path of a JDK 21+>"
# jenv (PowerShell): $env:JAVA_HOME = (jenv getjava).Trim()
```

## Repository layout

| Folder | What |
|---|---|
| `libs/core/` | the harness and its domain modules (`jllm-harness`, `jllm-commons`, `jllm-fs`, `jllm-sql`, the model clients, the sandboxes, MCP, REST, test support) |
| `libs/plugins/` | optional plugins (`jllm-js`, `jllm-dockerjs`, `jllm-pdf`, `jllm-docs`, `jllm-workflows`, `jllm-audit`, tracing, Redis cluster) |
| `libs/web/` | framework-free web modules (`jllm-web-commons`, `jllm-web-backup`), `jllm-test-ui` (tests of the web UI without a browser, test scope only) |
| `libs/frameworks/` | Spring Boot starters (web, harness, SQL, Redis cluster, OpenTelemetry, Micrometer) |
| `libs/jacoco/` | the JaCoCo aggregate report (profile with coverage) |
| `jllm-cli/`, `jllm-web/` | the two front ends |
| `wizards/` | `jllm-setup` (guided setup) and `jllm-eval-runner` |
| `eval/` | evaluation modules (Maven profile `eval`), result store and benchmarks |
| `configs/` | the named run configurations (`webSafe`, `cliSafe`, `unsafe`) used by `dev/`, `.run/`, the release and the demo; `configs/local/` is git-ignored, for personal ones |
| `dev/` | scripts run from a source checkout (below) |
| `dist/` | release packaging and everything shipped in or next to the zip (below) |
| `docker/` | image sources: `sandbox/` (the image of the Docker sandboxes), `web/` (the jllm-web image of `deploy/compose`) and their build scripts |
| `deploy/` | `compose/` (Caddy, PostgreSQL, LiteLLM and Keycloak profiles) and `demo/` (offline demo on the `fake` model) |
| `test/` | verification only: `stack/` (smoke, load, cluster and ZAP scripts), `compose/` (test overrides of `deploy/compose`), `fake-openai/` (fake OpenAI-compatible upstream) |
| `docs/` | documentation |

Maven takes module paths from the root: `mvn -pl libs/core/jllm-harness -am test`.

A change to the frontend of `jllm-web` is tested without a browser: see "Tests of the frontend" in its [README](jllm-web/README.md).

## Scripts layout

- `dev/`: `setup.*` (GraalJS set, SQL drivers, first build); `run-cli.*`, `run-web.*` run the apps from a source checkout
  with the configurations of `configs/`; `run-setup.*`, `run-eval-runner.*` start the two wizards; `OwaspReport.java`.
  The evaluation without the wizard: `mvn -Peval -pl eval/jllm-eval -am test`.
- `docker/`: `build-web-image.*`, `build-sandbox-image.*`.
- `dist/`: `release.sh` / `release.ps1` build the release zip from `template/` (including `fetch-sql-driver.*`, also used
  from a checkout), `configs/` and `graaljs/`; `installer/` holds the `setup` files released next to the zip.
- `.sh`, `.ps1` and `.cmd` variants (the `.cmd` starts the `.ps1`). A script finds the repository root from its own folder
  (one level up in `dev/`, `dist/`, `docker/`; two in `dist/graaljs/`, `dist/template/`).

## Dependency scan (OWASP dependency-check)

The Maven profile `owasp` is not active by default and there is no CI for it: run it locally.

```
export NVD_API_KEY=<your key>     # PowerShell: $env:NVD_API_KEY = "<your key>"
mvn -Powasp verify -DskipTests
```

- The key comes from the environment variable `NVD_API_KEY` (free, request one at https://nvd.nist.gov/developers/request-an-api-key).
  Without it the first database download is very slow and can be rate limited.
- The scan always writes `target/dependency-check-report.json`; `dev/OwaspReport.java` (JDK 21 source launcher, run
  by `exec-maven-plugin`) converts it to [docs/owasp_dc.md](docs/owasp_dc.md), which is committed.
- The build fails when a vulnerability has CVSS 7.0 or higher. The Markdown file is written before that check, so it is
  up to date even when the build fails.
- False positives go in [owasp-suppressions.xml](owasp-suppressions.xml): one entry per package and CVE, with the
  review notes and an expiry date. Review it at every release.
- Run the profile on the build server for every release.
- Convert a report by hand: `java dev/OwaspReport.java target/dependency-check-report.json docs/owasp_dc.md`.

## CI

Nightly Docker integration tests run in `.github/workflows/docker-it.yml`; SBOM (CycloneDX), license report and a Trivy scan of `docker/sandbox` run in `.github/workflows/supply-chain.yml`. Both can be started manually via workflow_dispatch.
