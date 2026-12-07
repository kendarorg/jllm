# jllm-swe

SWE-bench runner for the unchanged jllm harness. Per instance: clone at `base_commit`, run `jllm-cli --mode auto
--sandbox none --workdir <repo> --prompt <issue text>`, take `git diff` (without `.jllm/`) as the patch, write
`predictions.jsonl` (official format) and a summary under `eval/results/swe/<run>/`. Limits, cost cap and summary come
from [`../common`](../common).

```
uv sync
uv run pytest                                   # offline; the e2e test needs the jar and Java 21+
# fake-provider smoke (no model; pass = a patch was produced, not scored):
uv run jllm-swe --fake --instances tests/data.jsonl --source <local repo path>
# real run (needs a model), then score with the official harness (Docker, WSL/Linux):
uv run jllm-swe --instances verified.jsonl --provider anthropic --model <id> --limit 20
```

`--fake` replaces the prompt by a `!cannedlist` scenario built from the instance field `fake_edits`
(`[{path, content}]`): it checks CLI, tool gate, workdir, diff and result files, nothing about solving issues.
Scoring: `jllm_swe.score` wraps `python -m swebench.harness.run_evaluation` (install `swebench` where it runs).

Docker: the external daemon in `DOCKER_HOST` (currently `tcp://192.168.1.45:2375`, Ubuntu 22.04, 4 CPUs) is used for
scoring; no local path may be bind-mounted into containers, because the daemon is on another machine.
