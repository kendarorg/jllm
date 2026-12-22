# jllm-eval-runner

Local web app that runs every evaluation and benchmark of `eval/`, builds the reports and shows the results. It replaces
the shell scripts the eval folders used to have: no script options to remember, no environment variables to set by hand.

```
.\dev\run-eval-runner.ps1        # Windows: builds the runner when needed, opens the browser
dev/run-eval-runner.sh           # Linux, macOS
```

Options: `--port N` (default: a free port), `--no-browser`, `--rebuild`, `--repo DIR`. The launchers build the runner
when the jar is missing or older than its sources, and need Java 21+ (`JAVA_HOME`, else the `java` on the `PATH`) and
Maven for the build. The page address with its token is printed in the terminal. Build by hand:

```
mvn -Peval -pl wizards/jllm-eval-runner -am package
java -jar wizards/jllm-eval-runner/target/jllm-eval-runner.jar
```

## Pages

| Page | What it does |
|---|---|
| Checks | uv, Maven, Docker daemon (the selected one, see below; architecture, suggested workers `min(CPUs / 2, memory GB / 4)`), jllm-cli jar; a button builds the jar. |
| Environment | Variables given to every job: `DOCKER_HOST`, `PRICE_INPUT`, `PRICE_OUTPUT`, `PRICE_CACHE_READ`, `PRICE_CACHE_WRITE`, `JLLM_CLI_JAR`, and the provider keys. Also **Presets**: the **Active preset** is chosen here (saved in `settings.json`) and fills the form of every bench page when it opens; presets are saved from any page (sidebar **Save** or the "Presets" card of a bench page: all the values of its form, no keys) and deleted here. The `*.env` files of `eval/presets` are presets too (read-only; saving under the same name keeps a copy in `settings.json`); any `*API_KEY*` line in them is ignored. |
| jllm-eval | The feature suite through Maven: the `TARGET_*`, `JUDGE_*` and run settings as form fields, filled from the active preset. See [jllm-eval](../../eval/jllm-eval/README.md#running). |
| llama.cpp server | `up`, `status` or `down` of the llama.cpp server of `eval/jllm-eval/docker` on a remote Docker host with a GPU. See [Guided server setup](../../eval/jllm-eval/README.md#guided-server-setup). |
| harness-bench | The `jllm-harness-bench` step (Java, in the job's process) in batches. **What to run**: one checkbox each for jllm, opencode, mini, reference and fake. Options: see [jllm-harness-bench](../../eval/jllm-harness-bench/README.md). |
| SWE-bench | One page, the **Agent** select picks jllm (the `jllm-swe` step, Java, in the job's process), mini-SWE-agent or opencode: same instances, same scorer, in batches. See [jllm-swe](../../eval/jllm-swe/README.md). |
| Reports | Lists every raw run of `eval/results` (batches, scored, final, recorded). Actions: render the summaries of runs with newer data, rewrite `eval/index.md` and the pages under `eval/data`, record a finished run in the store `eval/data` (or replace it from its raw output), rewrite a run's total, compare checked harness-bench runs task by task, rebuild the jllm-eval run reports and summary. **Delete** removes the raw output of an unfinished run (not final, not recorded): its batch folders, its run or plan folder and its total, after listing them; refused while a job runs. |
| Jobs | Every job with its state, exit code and live log; **Stop**. |
| Runs | The recorded runs of every eval (`eval/data`, see [Results](../../eval/README.md#results)): per run a **Detail** checkbox (publishes `eval/data/<eval>/runs/<id>.md`), a Markdown **Note** (`notes/<n>.md`, linked from the run's row), **Rebuild** from the raw output when it is on this machine, **Delete** after a confirmation that lists everything removed: the run's lines and pages, its raw output and the files of the jobs that produced it (raw paths and jobs another run also lists stay). **Rebuild all** rebuilds every run whose raw output is here; of the others, it computes the averages (duration and tokens per task) again from their task lines in the store. Changes are refused while a job runs. |
| Results | `eval/index.md`, the pages of `eval/data`, the run folders and their `summary.md`. |

Each bench page is a form (blank = the bench's default), shows the exact commands and, for SWE-bench with agent jllm and
harness-bench, a cost **estimate** (mean cost per task of the earlier final, not capped, not fake runs of the same model
times tasks times trials; "no earlier run of this model" otherwise), and starts them after a confirmation. The runners
ask nothing. A **Resume run** list shows the bench's earlier run folders; choosing one resumes it (for jllm-swe and
harness-bench only `--resume` is passed: the run keeps its original parameters; a harness-bench `<stamp>` runs its
batches without a finished report; for mini-SWE-agent and opencode the batches that have a `summary.md` are skipped,
keep the other options as in the original run).

### jllm-eval

- Every setting comes from the form (filled from the active preset), else the provider default.
- Keys: `TARGET_API_KEY` / `JUDGE_API_KEY`, then `ANTHROPIC_API_KEY` / `NVIDIA_API_KEY`; a judge on the target's
  provider shares the target key; `ollama` and `llamacpp` use `none`. Keys are never read from a preset.
- Both endpoints are checked (they answer and serve the model) before Maven starts.

### llama.cpp server

Fields: action (`up`, `status`, `down`), model (`strong`, `alt`, `small`: `eval/jllm-eval/docker/<model>.env`), docker
host (a bare address or `user@host` becomes `ssh://`; blank: `LLM_DOCKER_HOST`, else `DOCKER_HOST`), models folder and
cache folder (paths on the docker host), port, server address. `up` checks docker (warning when the daemon lists no
nvidia runtime), the GPU (`nvidia-smi` in the server image, on the docker host) and the model file, runs
`docker compose pull` and `up -d --force-recreate`, waits for `/health` up to 10 minutes and reports the model id,
`n_ctx` and slots. No interactive prompts.

### harness-bench

The selected task ids come from the catalog of the upstream checkout (`.downloaded-libs/harness-bench`, cloned at the
pinned commit when missing): the tasks of the checked **Levels** (`base`, `lev1`; `lev2` is refused until its
containers exist) joined into one list sorted by id; ids, first N; **All** = every task of the levels). Batches of **Batch
size** tasks with all their trials (default 5; `0`, reference and fake = one run), each its own
run `<stamp>-bNN` (with several boxes checked the stamp of each is `<stamp>-<box>`); the plan is written to `eval/results/harness-bench/<stamp>/run.json`. A failed batch is resumed once,
exit 75 stops the job; summaries after each batch, `<stamp>-total.md` and the record at the end.

### SWE-bench

- **jllm:** batches of **Batch size** instances (default: the workers, 5 without workers; `0` = one single run), each
  batch its own run `<stamp>-bNN`. A failed batch is resumed once; exit 75 (usage limit) stops the job. After each
  batch the runner renders its `summary.md` from `run.json`; at the end it writes `eval/results/swe/<stamp>-total.md`
  and records the run when every batch is final. A fake model, instance ids or a resume run as one single run.
- **mini-SWE-agent, opencode:** batches (default: the workers) of agent, scoring and image pruning, each step retried
  once; exit 75 stops the job. The runner writes `predictions.jsonl`, calls the official harness
  (`python -m swebench.harness.run_evaluation`), reads its report and the trajectories (tokens) and writes `score.json`
  and `summary.md`; pruning is `docker rmi`. `total.md` in the run folder and the record at the end.
- The instance ids come from the Hugging Face datasets-server API (sorted, the first N), cached in
  `eval/results/_cache/dataset-ids/` (`HF_TOKEN` is used when set).

### Docker daemon

The runner selects the daemon (`DockerHost`): `DOCKER_HOST` when it answers, else the local one (Windows: the Docker
Desktop pipes, then `tcp://localhost:2375`; Linux, macOS: `tcp://localhost:2375`, `/var/run/docker.sock`, the per-user
Docker Desktop sockets); `ssh://` is not probed. Every step that touches Docker gets it as `DOCKER_HOST` (the Java
steps call the docker CLI with it). The Checks page uses the same selection.

### Python and Java

The SWE-bench and harness-bench runs are Java, in the job's process (`swe/`: the jllm run and opencode;
`harness/`: harness-bench: catalog, images, trials, grading; `docker/`: the docker CLI, image builds, tar copies, the
cached JRE; `run/`: caps, the jllm-cli result, CLI arguments, the `report` object). Python is left only for
mini-SWE-agent (`uv tool run`), the official SWE-bench harness
(`uv run --project eval/jllm-swe python -m swebench.harness.run_evaluation`), and what runs inside the containers
(harness-bench's grader and its mutation report, upstream's `harnessbench.grading` in the grader image). Every
summary, total, the store `eval/data` with its pages (`store/`) and the jllm-eval reports (`eval/jllm-eval-report`)
are computed by the runner in Java (`report/`).

## Behaviour

- **One job at a time**: a second start is refused while a job runs (model evals and benchmarks share rate limits,
  model servers and the Docker host).
- **Detached jobs**: a job runs in its own worker process. Closing the browser, closing the runner or stopping it
  (Ctrl+C) does **not** stop the job. The worker pid is kept in `eval/results/_runner/<job>.pid`; a restarted runner
  picks the running job up again (log, state, Stop). At startup, pid files of processes no longer running are removed.
- **Stop** asks the worker to stop (`<job>.stop`, on every OS): it removes the containers and volumes of the running
  SWE-bench or harness-bench step, kills the processes it started and exits. A worker still running after 30 s is
  killed with its processes (its containers may stay then: `docker ps`).
- Output goes to `eval/results/_runner/<job>.log` (git-ignored), the job record to `<job>.json` when it ends.
- Exit codes of the benches are explained on the job page (3 unfinished and 75 usage limit: resume the run).
- The store `eval/data` and the pages generated from it (`eval/index.md`, `eval/data/<eval>/`) are never written while a
  run is going: a batched run is recorded when its last batch is done and every batch is final, a single run when its
  summary is rendered with a final or capped status (fake runs and runs not yet scored never), a jllm-eval run when
  Maven ends (every run folder the suite wrote, with the job). The Reports page records a finished run that is not
  recorded yet.
- **Keys** (`*KEY*`, `*TOKEN*`, `*SECRET*`, `*PASSWORD*`) entered on the Environment page are held in memory only, for
  the life of the runner, and never written or shown again. Keys in the environment of the shell the runner was started
  from are inherited. Other variables and the last form values are saved in `~/.jllm-eval-runner/settings.json`.
- Maven jobs get the JDK the runner runs on as `JAVA_HOME`, unless `JAVA_HOME` is set on the Environment page.
- The server listens on 127.0.0.1 only; the API needs the token of the printed link.

## Adding a bench

Benches are declared in `src/main/resources/benches.json`: title, group, working folder, driver (`jllm-eval`,
`llama-server`, `harness-bench`, `swe-bench`, `reports`, in `driver/`), required checks,
key variables, run folders and resume rules, and the fields (`text`, `number`, `decimal`, `select`, `bool`, `list`,
`checks`, `run`; with a `flag` the field is a command-line option, otherwise the driver
reads its value). Drivers are Java classes in `driver/`; jobs run in `job/JobWorker`.
`BenchCatalogTest` checks every bench loads and its folders exist.
