# jllm-harness-bench: run levels

Builds on the correction plan (`harnessbench.md`). Counts from upstream at the pinned commit b8d8963.

| Level | What it holds | Tasks |
|---|---|---|
| base | Software Engineering tasks with no hook and no own Dockerfile (the current run) | 71 |
| lev1 | Every other domain, same kind of task | 95 |
| lev2 | Tasks with a hook, an own Dockerfile, or both | 27 |
| left out | Tasks that declare a semantic judge | 79 |
| left out | Images, video or sound in the input or required output (051 png, 272 mp4) | 2 |

Office files (Word, Excel, PowerPoint, PDF) are text work; the agent image already has the office toolchain.

## Done

- Steps 1 and 2: `Task.level()` / `Task.leftOut()` (the media filter looks at the file types of the seed workspace and of
  the required artifacts), `Levels`, `--level` (repeatable, replaces `--domain`), selection of several levels as one list
  sorted by id, `--id` checked against the requested levels, `--limit` on the joined list, resume refuses other levels.
- Report: Levels line in the summary, the batch total and the store run page; Level column in the task tables; per-level
  pass rate and statistics when a run has more than one level; Levels column in the store runs index, the store page
  and the Reports runs list of the eval runner; `params.levels` in the run line; compare marks runs of different
  levels as not comparable and compares only tasks present in every run. Runs from before the levels show `base`.
- Eval runner page: **Levels** checkboxes (base, lev1, lev2); lev2 is refused until it is built.

## Left

1. Reference and fake runs of lev1 (expect 95 of 95 and zero) and of base + lev1.
2. lev2, Dockerfile tasks without hooks (255-261, 266-268, 273): build each task's environment image on the daemon,
   a thin layer per harness (Java and jar for jllm, the binary for opencode, the package for mini), tagged per task,
   upstream commit and harness; upstream's environment check in the built image and in the grader. The proxy moves to
   a sidecar container sharing the agent container's network, for every level.
3. lev2, hook tasks without a Dockerfile (003, 039, 052, 066, 094, 131, 135, 241): a trusted helper container per trial
   from upstream's controller environment, mounting the same workspace and runtime volumes at the same paths. It runs
   the prepare step before the agent (values filled into the prompt), keeps services running (sockets in the runtime
   folder or a private network; private state only in the helper), runs the stop step after the agent (also on timeout
   or error) and returns the environment's own workspace changes, which the change check subtracts. Hooks that start
   containers get the same Docker daemon; only trusted task code runs there.
4. lev2, tasks with both (262-265, 269-271, 274).
5. Reference mode for lev2 runs each task's reference setup step. Then lift the lev2 refusal in `Levels.RUNNABLE`.
6. Model runs per level and for the full combination.

## What to expect

- lev1 should behave like base; the paper's overall figures (about 51% of tasks at 0.8 or more, about 26% fully passed)
  are a fair guide.
- lev2 tasks lean on services, Git and stateful environments: the most likely to separate harnesses.
- A combined run's pass rate is only comparable with runs of the same combination.
