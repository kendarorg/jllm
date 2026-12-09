# Plan: `eval/` folder (open items)

NO RETROCOMPATIBILITY

The layout (`eval/jllm-eval`, `eval/common`, `eval/README.md`, `.gitignore`) is done. Runners drive the shaded
`jllm-cli` jar (`JLLM_CLI_JAR`, else `jllm-cli/target/jllm-cli-*-jllm.jar`). Python tooling: `uv`; Python 3.10+;
scripts in bash and PowerShell; presets never hold keys; Python tests need no network, Docker or LLM.
Benchmark flow: [harborswe](harborswe.md).

## Open

1. `eval/jllm-swe` (first benchmark), then `eval/jllm-harbor` (smoke first), per [harborswe](harborswe.md) tasks 1-2.
   Each: `pyproject.toml` with pinned dependency, package, `scripts/`, `envs/` presets, `tests/`.
2. `eval/common` pytest runs on Linux and macOS (green on Windows only).
3. `chmod +x` on `.sh` files when committing.
