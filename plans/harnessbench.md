
Enrico DR <enrico.daros@gmail.com>
Wed, Dec 16, 10:16 AM (1 day ago)
to enrico.daros

# jllm-harness-bench: correction plan

Branch reviewed: reorganize261210, folder eval/jllm-harness-bench, against upstream Qihoo360/harness-bench at the pinned commit b8d8963.

## Why

All harnesses with all models pass about 40% (±10) of the 71 runnable Software Engineering tasks, and Haiku scores the same as Qwen.

- **What is correct.** The grading path is a faithful copy of upstream: the same workspace snapshot, the same change report, the same way of calling the grader, and the same pass/fail rule. The workspace seeding and the prompt text also match.
- **What the paper shows.** It reports, for Software Engineering, about 23% of tasks fully passed and about 39% scoring 0.8 or more. Models differ very little from one another. So a result around 40% that hardly changes with the model is largely what this benchmark produces.
- **What is still wrong.** The run conditions differ from upstream and from one harness to another: turn limit, output limit, context, temperature, thinking, the agent image, and the grader's runtime folder. Tokens are counted separately by each harness, and thinking tokens are read but then thrown away.
- **Not covered here.** The known bug in the bench data provider (the "negate bug") is outside this review.

## Run settings (paper values, the same for every harness)

- Turns: 150 model calls per task.
- Output: at most 32768 tokens per call. For each call the proxy lowers this so that prompt plus output always fits within the model's maximum length.
- Context: 200000 tokens.
- Temperature: 1.0.
- Thinking: high. For Qwen and Gemma this simply means thinking is switched on.
- Timeout: each task's own timeout.
- Container: 4 GB memory, 2 CPUs, 512 processes.
- Server side, recorded with every run: model and version, reasoning parser, whether thinking is on by default, and the maximum model length. The Qwen server must run with the Qwen reasoning parser and with thinking on.

## Phase 0: prove the grading path first

This phase decides whether anything else needs fixing before money is spent on model runs.

- Add a reference mode. It skips the agent, takes the task's seed plus the known-good solution shipped with every task (leaving out its setup script), and grades that as the final workspace. All 71 tasks must pass; any task that fails points to a runner bug.
- Keep the fake mode as the opposite check: an untouched workspace must score zero.
- Add a comparison of runs task by task. It shows which tasks fail in every run (a setup or environment cause) and which fail only for some models or harnesses.
- Tests: the reference mode on a small bundled example task, and the task-by-task comparison.

## Phase 1: a proxy in each trial (same budget and same counting for every harness)

- A small proxy, using only the Python standard library, is copied into the agent container and started there before the agent. This keeps everything working with the remote Docker daemon. Each harness is pointed at the proxy, which forwards calls to the real model endpoint. It handles OpenAI chat completions, the OpenAI Responses API and Anthropic Messages.
- **Settings it enforces:**
    - It refuses the 151st call and records the refusal.
    - It sets the temperature.
    - It lowers the output limit per call as described above.
    - It applies the thinking setting the way upstream does:
        - Qwen and Gemma on chat completions get the template switch that turns thinking on, and no effort level;
        - other chat models get effort high;
        - the Responses API gets effort high and keeps the encrypted reasoning;
        - Anthropic gets adaptive thinking with effort high.
- **What it records:**
    - one line per model call, never including credentials;
    - a session summary with input, cache read, cache write, output and thinking tokens, the number of calls, and token coverage (the share of calls that came back with usage data).
- **Thinking tokens:**
    - The provider's own reported number is used first.
    - If it is missing, the reasoning text is counted with the model server's tokenize endpoint.
    - If that is not possible, it is estimated from the text length.
    - Each count says which of the three it was.
    - Thinking is part of output and is never added on top of it.
- For streamed chat calls the proxy asks the server to include usage data. A call cut off before its usage arrives is shown as partial, not estimated.
- The runner copies both files out of the container into the task's result folder. If the number of recorded calls does not match the number forwarded, the task is reported as an infrastructure error.
- Tests: the proxy against a fake model server for each of the three API styles, covering usage reading, the turn limit, the output clamp, and the thinking switch for Qwen and for other models.

## Phase 2: harness settings and environment

- Runner options:
    - the turn limit defaults to 150 and thinking defaults to high;
    - new options for output limit, context, temperature and the model's maximum length;
    - every value is recorded in the run's parameters.
- opencode:
    - gets the turn limit, temperature, context, output limit and thinking effort in its configuration;
    - runs with its build agent and the workspace as its folder, as upstream runs it;
    - uses the OpenAI provider package for GPT models, as upstream does.
- mini: gets temperature, output limit and thinking settings, and talks to the model through the proxy.
- jllm: gets the output limit and temperature passed through.
- Agent image: install the same Python task toolchain as upstream's harness images (office document, PDF, image and slug libraries, among others). Give the image a new version so old images are not reused.
- Grader: copy the agent's runtime folder out of the agent container and hand it to the grader, instead of an empty folder.
- Prompt: add the workspace change contract only when the task actually declares one, as upstream does.

## Phase 3: jllm itself

- **Thinking for Qwen and Gemma.** The OpenAI-compatible client must switch thinking on through the chat template switch when the thinking level is above off, on every server and not only llama.cpp, and must not send an effort level together with it. Today it sends an effort level that vLLM serving Qwen ignores, so whether Qwen thinks depends on how the server happens to be started.
- **Thinking tokens.** The clients already read the thinking count from the provider, but it is lost in four places:
    - the stored chat totals have no field for it;
    - the headless run sets it to zero when it writes its result file;
    - the result file has no field for it;
    - sub-agent usage sets it to zero.

  Fix all four. Old stored chats read as zero thinking.
- **Missing thinking count.** When the provider reports no thinking count but reasoning text was streamed, estimate the count from that text and mark it as estimated.
- **Tests:** the thinking switch for Qwen, the estimate fallback, and the thinking field in the result file.

## Phase 4: results and report

### Kept as today

- Run header:
    - status, date, model and jllm commit;
    - passed count and pass rate;
    - trial statistics when there are several trials;
    - wall-clock duration of the whole run;
    - cost in total and per task;
    - token total and per task, with input, output, cache read and cache write;
    - tasks over a cost cap, tasks not scored, and the list of setup errors.
- The parameters table.
- The per-task table: result, outcome, turns, cost, duration, patch, denied calls and note.
- The runs index: date, run, model, status, passed, pass rate, cost, cost per task, tokens, tokens per task, duration and commit.
- The overall results file with its current fields.

### Harness name

- The harness (jllm, opencode or mini) is recorded as its own value with every run. The model field holds only the model, with no harness tag in it.
- The run header gets a harness line right after the model.
- The runs index and the combined index of all benchmarks get a harness column next to the model column.
- The overall results file gets a harness field.
- Older rows and records have the harness inside the model name. They are read back by taking the bracketed name out of the model; when there is none, the harness is jllm.
- For a run split into batches, the combined row shows the harness the same way as the model, and lists every harness if batches ever differ.

### Per-task measurements

- Every task records how long the agent worked. The runner times this itself, the same way for all three harnesses (today opencode and mini report none).
- Every task records its tokens from the proxy: input, output, thinking, cache read and cache write. Each harness's own figures are kept for comparison.
- Thinking is part of output and is never added twice; it is shown on its own beside the total.
- Each task notes how its thinking count was obtained: reported, counted from the reasoning text, or estimated from its length.

### Statistics in the run summary

- A thinking total next to the existing token total in the header. The header keeps its current wording, so the code that combines batches can still read it.
- A statistics section giving total, average, minimum and maximum for:
    - duration;
    - tokens with thinking included;
    - each token part: input, output, thinking, cache read, cache write;
    - turns;
    - cost.
- Each minimum and maximum names its task, and each line says how many tasks it covers.
- Tasks that never ran because of infrastructure or setup errors are left out, so a crashed task cannot show up as a false minimum of zero.
- The statistics are given three times: for all tasks, for passed tasks, and for failed tasks. This separates tasks that fail quickly from tasks that run out of turns or time.
- One line gives the thinking sources (how many tasks reported, counted or estimated) and the share of model calls that came back with usage data.
- The per-task table adds three columns: total tokens, thinking tokens, and where the thinking number came from.

### Index and batches

- The runs index also gets a thinking column. Old rows get a dash in both new columns, harness and thinking, unless the harness can be read from the model name.
- For runs split into batches, totals are added up across the batches. Averages, minimums and maximums are computed again from all the task results together, because they cannot be combined from per-batch summaries.
- The overall results file also gets thinking tokens, total duration, and average duration and tokens per task.

### Checks

- Everything shown today is still shown, unchanged.
- The harness is right for new runs and for old rows: the bracketed name when there is one, otherwise jllm.
- A task with an infrastructure error is left out of the statistics, and its task count goes down by one.
- When no task passed, the passed-tasks section says "none".
- The task named next to each minimum and maximum is correct.
- Thinking is never added on top of output.
- Old index rows and batch summaries without a thinking line still read correctly.

## Phase 5: validation runs

- Run the reference mode (expect 71 of 71) and the fake mode (expect zero).
- Run Haiku and Qwen on jllm, opencode and mini, all 71 tasks, with the settings above.
- Check that:
    - token coverage is complete, or each gap is explained;
    - every Qwen call shows thinking switched on in the call log;
    - no task ends as truncated because of the output limit;
    - the task-by-task comparison shows which differences come from the model and which from the setup.
- Update the folder's README status and the harness-bench plan in the plans folder.

## Order

Phase 0 comes first. Phase 1 follows. Phases 2, 3 and 4 can then be built at the same time; Phase 4 needs only the new per-task fields, not the proxy. Phase 5 comes last.

## What to expect

If Haiku and Qwen still end up within a few points of each other after these fixes, the cause is the benchmark itself, which separates models only narrowly in the paper too, not the runner.