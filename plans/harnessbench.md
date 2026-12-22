# jllm-harness-bench: remaining work

Phases 0-4 of the correction plan (reference mode, run comparison, per-trial proxy, harness settings and image,
jllm thinking fixes, report statistics) are implemented and unit tested. Runner code is in `eval/jllm-eval-runner`.
What is left: three small report gaps and the validation runs.

## Run settings (paper values, the same for every harness)

- Turns: 150 model calls per task.
- Output: at most 32768 tokens per call, lowered per call by the proxy so prompt plus output fits the model's maximum length.
- Context: 200000 tokens.
- Temperature: 1.0.
- Thinking: high. For Qwen and Gemma this means thinking is switched on.
- Timeout: each task's own timeout.
- Container: 4 GB memory, 2 CPUs, 512 processes.
- Server side, recorded with every run: model and version, reasoning parser, whether thinking is on by default, and the maximum model length. The Qwen server must run with the Qwen reasoning parser and with thinking on.

## Report gaps

- Done: a run split into batches is marked `inconsistent (...)` (not final) when a batch differs from the first in
  harness, model, label or a parameter other than tasks, instances and workers; the stored parameters give the task
  count and instances of the whole run. mini/opencode SWE-bench runs with more than one model are marked the same way.
- Done: each harness's own token figures are kept per part (`harness_usage`: input, output, thinking, cache read,
  cache write) in run.json and in the store's task lines, with `calls` and `calls_with_usage`; the run page shows the
  call coverage and the summed harness figures. Unverified: whether opencode's output includes its reasoning; the
  first opencode run with thinking shows it (harness output against proxy output minus proxy thinking).
- Done: the store keeps `avg_task_s` and `tokens_per_task` over the task lines that ran; `duration_s` is the wall
  clock only (no fallback to the task sum). Rebuild all fills the averages of runs without raw output from their task lines.

## Validation runs

- Run the reference mode (expect 71 of 71) and the fake mode (expect zero).
- Run Haiku and Qwen on jllm, opencode and mini, all 71 tasks, with the settings above. The existing runs (2026-12-15) predate the fixes (50 turns, no proxy data) and there is no Qwen mini run.
- Check that:
    - token coverage is complete, or each gap is explained;
    - every Qwen call shows thinking switched on in the call log;
    - no task ends as truncated because of the output limit;
    - the task-by-task comparison shows which differences come from the model and which from the setup.
- Update the README status of `eval/jllm-harness-bench` and this plan.

## What to expect

If Haiku and Qwen still end up within a few points of each other after these fixes, the cause is the benchmark itself,
which separates models only narrowly in the paper too, not the runner.
