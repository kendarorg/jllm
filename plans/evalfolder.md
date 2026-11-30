# Plan: `eval/` folder (jllm-eval + jllm-harbor + jllm-swe)

NO RETROCOMPATIBILITY

## Goal
Group the evaluation tooling under `eval/`: the existing in-process suite plus Python runners for Terminal-Bench/Harbor and SWE-bench.
CLI changes and benchmark flow: `plans/harborswe.md`.

## Status
Done: the `eval/jllm-eval` move and build wiring, `.gitignore`, `eval/README.md`, `eval/common` (pytest green on
Windows). `eval/jllm-swe` and `eval/jllm-harbor` were removed on 2026-11-25 and are to be redone with
`plans/harborswe.md` tasks 4-5.
- Open: task 1 below; Linux/macOS pytest runs; `chmod +x` on `.sh` when committing.

## Design
```
eval/
  README.md          parts, when to use which, "never during a model eval" rule
  jllm-eval/         moved from core/jllm-eval (src/test, scripts/, docker/, eval-models/, eval-results/, FEATURES.md, FRAGILE_CASES.md, README.md)
  jllm-harbor/       Python: pyproject.toml (harbor pinned), jllm_harbor/{agent.py,trajectory.py,install.sh}, jobs/{smoke,full}.yaml,
                     scripts/ (+envs/ presets, never keys), tests/ (pytest, no network)
  jllm-swe/          Python: pyproject.toml (swebench pinned, datasets), jllm_swe/{run,prompt,predictions,score}.py,
                     subsets/verified-20.txt, scripts/ envs/ tests/
  common/            shared tiny package: install.sh (JRE+jar), result.py (read --json-result), budget.py (cost/turn cap), report.py (summary + history index)
  results/           git-ignored raw output; only Markdown summaries tracked
```
- Only `jllm-eval` is a Maven module; runners drive the shaded `jllm-cli` jar (`JLLM_CLI_JAR`, else `jllm-cli/target/jllm-cli-*-jllm.jar`). `jllm-cli` stays at repo root.
- No `eval/pom.xml` aggregator unless a second Maven module appears.
- Python tooling: `uv` (venv, deps, lockfile, running); no venv+pip path.
- Scripts in bash and PowerShell; Python 3.10+; presets never hold keys; Python tests need no network, Docker or LLM.

## Tasks
1. `eval/jllm-swe` (first benchmark), then `eval/jllm-harbor` (smoke first), with `plans/harborswe.md` tasks 4-5.
