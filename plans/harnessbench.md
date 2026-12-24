# jllm-harness-bench: remaining work

Runner code is in `eval/jllm-eval-runner`. What is left: the validation runs.

## Run settings (paper values, the same for every harness)

- Turns: 150 model calls per task.
- Output: at most 32768 tokens per call, lowered per call by the proxy so prompt plus output fits the model's maximum length.
- Context: 200000 tokens.
- Temperature: 1.0.
- Thinking: high. For Qwen and Gemma this means thinking is switched on.
- Timeout: each task's own timeout.
- Container: 4 GB memory, 2 CPUs, 512 processes.
- Server side, recorded with every run: model and version, reasoning parser, whether thinking is on by default, and the maximum model length. The Qwen server must run with the Qwen reasoning parser and with thinking on.

## Validation runs

- Run the reference mode (expect 71 of 71) and the fake mode (expect zero).
- Check in the first opencode run with thinking whether its output figure includes reasoning (harness output against
  proxy output minus proxy thinking).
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
