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

## Scripts layout

- `scripts/setup/`: `setup.*` (GraalJS set, SQL drivers, first build) and `fetch-sql-driver.*`; `.sh`, `.ps1` and `.cmd` variants.
- `scripts/run/`: `run-cli.*`, `run-web.*`, `run-eval.*` run the apps from a source checkout with the configurations of `samples/runConfigs/`.
- `scripts/tools/`: `build-sandbox-image.sh`, `OwaspReport.java`.
- `scripts/release/`: `release.sh` / `release.ps1` build the release zip from `template/`, `samples/runConfigs/` and `graaljs/`; `setup/` holds the `setup` files released next to the zip.
- Every script finds the repository root two levels above its own folder.

## Dependency scan (OWASP dependency-check)

The Maven profile `owasp` is not active by default and there is no CI for it: run it locally.

```
export NVD_API_KEY=<your key>     # PowerShell: $env:NVD_API_KEY = "<your key>"
mvn -Powasp verify -DskipTests
```

- The key comes from the environment variable `NVD_API_KEY` (free, request one at https://nvd.nist.gov/developers/request-an-api-key).
  Without it the first database download is very slow and can be rate limited.
- The scan always writes `target/dependency-check-report.json`; `scripts/tools/OwaspReport.java` (JDK 21 source launcher, run
  by `exec-maven-plugin`) converts it to [docs/owasp_dc.md](docs/owasp_dc.md), which is committed.
- The build fails when a vulnerability has CVSS 7.0 or higher. The Markdown file is written before that check, so it is
  up to date even when the build fails.
- False positives go in [owasp-suppressions.xml](owasp-suppressions.xml): one entry per package and CVE, with the
  review notes and an expiry date. Review it at every release.
- Run the profile on the build server for every release.
- Convert a report by hand: `java scripts/tools/OwaspReport.java target/dependency-check-report.json docs/owasp_dc.md`.

## CI

Nightly Docker integration tests run in `.github/workflows/docker-it.yml`; SBOM (CycloneDX), license report and a Trivy scan of `docker/sandbox` run in `.github/workflows/supply-chain.yml`. Both can be started manually via workflow_dispatch.
