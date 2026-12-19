# Harbor / Terminal-Bench adapter (`eval/jllm-harbor`)

- [ ] `JllmAgent(BaseInstalledAgent)`; `run()` executes `java -jar jllm.jar --mode auto --workdir <cwd> --prompt <instruction> --max-turns N --timeout T --json-result /logs/jllm-result.json`.
- [ ] Key via env only; parse result into Harbor token/cost fields.
- [ ] Per-task cost cap enforced in the adapter (`eval/common/budget.py`; `jllm-cli` stays unchanged); capped runs are marked, never benchmark results.
- [ ] Read exec output through files (WSL `localhost:2375` problem) or reject such an endpoint.
- [ ] Smoke 3-5 tasks, then full set; record model, commit, limits, pass rate, cost per task in `eval/results/harbor/`.
- [ ] Done: 5 Terminal-Bench tasks end to end with score and cost; tests green on all three OS.
