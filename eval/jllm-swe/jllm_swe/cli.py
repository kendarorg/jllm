"""``jllm-swe``: fetch instances, ask how much to run, run the agent in the instance containers, score.

Exit codes: 0 ok; 1 failed (also: scoring); 2 bad options; 3 instances left unfinished; 75 provider usage limit or quota
(resume with ``--resume RUN_ID``); 130 interrupted.
"""

from __future__ import annotations

import argparse
import os
import sys
import time
import urllib.request
from datetime import datetime
from pathlib import Path

from pathlib import Path

from jllm_eval_common.runinfo import find_jar, pricing_from_env, results_dir

from . import container, plan, runner
from .fetch import fetch_rows, write_rows
from .instances import Instance, load_instances
from .profile import sha256_file
from .prompt import FAKE_MODES
from .runspec import DEFAULT_DATASET, DEFAULT_MAX_TURNS, DEFAULT_SPLIT, DEFAULT_TIMEOUT, THINKING_LEVELS, RunSpec
from .score import MIN_FREE_GB, score_run

MIN_FREE_RUN_GB = 10  # for the images and containers of a run, not for scoring


def build_parser() -> argparse.ArgumentParser:
    ap = argparse.ArgumentParser(prog="jllm-swe", description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--dataset", help=f"default {DEFAULT_DATASET}")
    ap.add_argument("--split", help=f"default {DEFAULT_SPLIT}")
    ap.add_argument("--instances", help="JSONL of instances instead of the dataset (fixtures; not scored unless --score)")
    ap.add_argument("--id", action="append", dest="ids", help="only this instance (repeatable)")
    ap.add_argument("--limit", type=int, help="the first N instances of the dataset")
    ap.add_argument("--trials", type=int, help="runs per instance (default 1; fake runs always 1)")
    ap.add_argument("--yes", action="store_true", help="no questions, no confirmation; more than 20 instances allowed")
    ap.add_argument("--resume", metavar="RUN_ID", help="run only what has no final result yet; parameters stay as they were")
    ap.add_argument("--run-id")
    ap.add_argument("--fake", nargs="?", const="gold", choices=FAKE_MODES, help="fake provider, no model: gold (default), noop or edits")
    ap.add_argument("--provider")
    ap.add_argument("--model")
    ap.add_argument("--base-url")
    ap.add_argument("--key-env", action="append", help="name of one more environment variable to hand to the CLI (e.g. a proxy key)")
    ap.add_argument("--thinking", choices=THINKING_LEVELS, help="reasoning effort of the agent's requests; default: the provider's own")
    ap.add_argument("--max-turns", type=int, help=f"default {DEFAULT_MAX_TURNS}")
    ap.add_argument("--timeout", type=int, help=f"seconds per instance, default {DEFAULT_TIMEOUT}")
    ap.add_argument("--max-task-cost", type=float, help="opt-in cap; the run is then marked capped, never a benchmark result")
    ap.add_argument("--max-run-cost", type=float, help="opt-in cap; the run is then marked capped, never a benchmark result")
    ap.add_argument("--workers", type=int, help="containers in parallel (default 2; asked on a terminal)")
    ap.add_argument("--score-workers", type=int, help="parallel evaluations of the official harness")
    ap.add_argument("--net", choices=("closed", "open"), help="network of the agent containers: closed (internal network, model endpoint only; needs --network; default) or open (internet reachable; the run is not isolated)")
    ap.add_argument("--network", help="docker network: with --net closed an internal one where only the model endpoint is reachable; with --net open optional (default bridge)")
    ap.add_argument("--prune-images", action=argparse.BooleanOptionalAction, default=True, help="remove the instance images no longer needed: after each instance without scoring, else after scoring (default on; --no-prune-images keeps them)")
    ap.add_argument("--memory", help="container memory limit, default 4g")
    ap.add_argument("--cpus", type=float, help="container CPUs, default 2")
    ap.add_argument("--xmx", help="JVM heap, default 1g")
    ap.add_argument("--system-prompt-file", help="text appended to the system prompt (fixed per run, hash recorded)")
    ap.add_argument("--backend", choices=("container", "host"), help="host: fake runs on a local fixture only")
    ap.add_argument("--source", help="host backend: clone source, {repo} = owner/name (a local path works)")
    ap.add_argument("--no-score", action="store_true")
    ap.add_argument("--score", action="store_true", help="score also a run made from --instances")
    return ap


# options that fix the result of a run: a resume may repeat them but not change them
RESUME_FIXED = (
    "dataset", "split", "trials", "provider", "model", "base_url", "thinking", "max_turns", "timeout", "max_task_cost", "max_run_cost",
    "fake", "backend", "source", "net", "network", "memory", "cpus", "xmx", "system_prompt_file",
)


def check_resume(a: argparse.Namespace, spec: RunSpec) -> None:
    bad = [f"--{n.replace('_', '-')}" for n in RESUME_FIXED if getattr(a, n) is not None and getattr(a, n) != getattr(spec, n)]
    if spec.system_prompt_file:
        p = Path(spec.system_prompt_file)
        if not p.is_file() or sha256_file(p) != spec.system_prompt_sha256:
            bad.append(f"the system prompt file {p} changed or is missing since the run started")
    if a.ids and tuple(a.ids) != spec.instance_ids:
        bad.append("--id")
    if a.limit is not None and a.limit != len(spec.instance_ids):
        bad.append("--limit")
    if bad:
        raise SystemExit("ERROR: a resume keeps the original parameters; differing: " + "; ".join(bad))


def check_keys(spec: RunSpec, env: dict[str, str]) -> dict[str, str]:
    """Values of the key variables to hand to the CLI; error when the provider's one is missing."""
    names = container.key_env_names(spec.provider, spec.key_env)
    missing = [n for n in names if not env.get(n)]
    if missing:
        raise SystemExit(f"ERROR: no API key in the environment: set {', '.join(missing)} (or use --fake for a run without a model)")
    return {n: env[n] for n in names}


def check_model_server(spec: RunSpec, wait_s: int = 300, pause_s: int = 10, probe=None) -> None:
    """A run on a server of ours (``--base-url``) starts only when the server answers: it is asked for its models for up to
    ``wait_s`` seconds (a busy or reloading server may need minutes). No server, no run: instances would end as failures."""
    if spec.fake or not spec.base_url:
        return
    url = spec.base_url.rstrip("/") + "/models"

    def ask() -> None:
        with urllib.request.urlopen(url, timeout=30) as r:
            r.read(1)

    probe = probe or ask
    deadline = time.monotonic() + wait_s
    while True:
        try:
            probe()
            return
        except Exception as e:  # any failure to answer: urllib, socket and http errors
            if time.monotonic() >= deadline:
                raise SystemExit(f"ERROR: the model server does not answer at {url} ({e}); start it, then run again")
            print(f"waiting for the model server at {url} ({e})", file=sys.stderr)
            time.sleep(pause_s)


def spec_from_args(a: argparse.Namespace, ids: tuple[str, ...], trials: int) -> RunSpec:
    fake = a.fake
    if not fake and not a.provider:
        raise SystemExit("ERROR: give --provider (and --model), or --fake for a run without a model")
    try:
        return RunSpec(
            instance_ids=ids,
            dataset=a.dataset or DEFAULT_DATASET,
            split=a.split or DEFAULT_SPLIT,
            trials=trials,
            provider=a.provider,
            model=a.model,
            base_url=a.base_url,
            thinking=a.thinking,
            max_turns=a.max_turns or DEFAULT_MAX_TURNS,
            timeout=a.timeout or DEFAULT_TIMEOUT,
            max_task_cost=a.max_task_cost,
            max_run_cost=a.max_run_cost,
            fake=fake,
            backend=a.backend or ("host" if fake == "edits" else "container"),
            source=a.source or "https://github.com/{repo}.git",
            network=a.network,
            net=a.net or "closed",
            memory=a.memory or "4g",
            cpus=a.cpus or 2.0,
            xmx=a.xmx or "1g",
            system_prompt_file=str(Path(a.system_prompt_file).resolve()) if a.system_prompt_file else None,
            system_prompt_sha256=sha256_file(Path(a.system_prompt_file)) if a.system_prompt_file else None,
            key_env=tuple(a.key_env or ()),
        )
    except ValueError as e:
        raise SystemExit(f"ERROR: {e}") from e


def ask_workers(is_interactive: bool, client, a: argparse.Namespace, will_score: bool) -> tuple[int, int]:
    """(agent workers, score workers), sized from the daemon."""
    workers, score_workers = a.workers, a.score_workers
    if client is None:
        return workers or 1, score_workers or 1
    size = container.daemon_size(client)
    proposal = container.propose_workers(size["ncpu"], size["mem_total"])
    gb = size["mem_total"] / 2**30
    if is_interactive:
        print(f"Docker daemon: {size['ncpu']} CPUs, {gb:.0f} GB memory: about {proposal} workers fit (min(CPUs/2, GB/4)).")
        if workers is None:
            workers = plan._ask_int(input, "Workers for agent runs", plan.DEFAULT_AGENT_WORKERS)
        if score_workers is None and will_score:
            score_workers = plan._ask_int(input, "Workers for scoring", plan.DEFAULT_SCORE_WORKERS)
    workers = workers or min(plan.DEFAULT_AGENT_WORKERS, proposal)
    score_workers = score_workers or min(plan.DEFAULT_SCORE_WORKERS, proposal)
    if workers > proposal:
        print(f"WARNING: {workers} workers is above the {proposal} this daemon fits (CPU and memory).", file=sys.stderr)
    return workers, score_workers


def check_free_disk(client) -> None:
    """Refuses to start when the Docker root is nearly full: pulls and containers would fail instance by instance."""
    free = container.free_disk_gb(client, container.daemon_size(client)["root"])
    if free is not None and free < MIN_FREE_RUN_GB:
        raise SystemExit(f"ERROR: the Docker root has {free:.1f} GB free (need {MIN_FREE_RUN_GB} GB at least): free space first (docker image prune, docker builder prune)")


def warn_disk(client) -> None:
    size = container.daemon_size(client)
    free = container.free_disk_gb(client, size["root"])
    if free is None:
        print(f"WARNING: cannot read the free disk of the Docker root; scoring with --cache_level env needs about {MIN_FREE_GB} GB.", file=sys.stderr)
    elif free < MIN_FREE_GB:
        print(f"WARNING: the Docker root has {free:.0f} GB free; scoring with --cache_level env needs about {MIN_FREE_GB} GB.", file=sys.stderr)


def main(argv: list[str] | None = None) -> int:
    a = build_parser().parse_args(argv)
    results = results_dir()
    env_vars = dict(os.environ)
    is_interactive = plan.interactive(a.yes)
    pricing = pricing_from_env()

    if a.resume:
        run_dir = results / "swe" / a.resume
        if not (run_dir / "run.json").is_file():
            raise SystemExit(f"ERROR: no run to resume: {run_dir}")
        state = runner.RunState.load(run_dir)
        spec = state.spec
        check_resume(a, spec)
        instances = load_instances(run_dir / "instances.jsonl")
        run_id = a.resume
    else:
        if a.ids and a.limit is not None:
            raise SystemExit("ERROR: --id and --limit exclude each other")
        fake = a.fake is not None
        limit, trials = plan.decide_size(ids=a.ids, limit=a.limit, trials=a.trials, fake=fake, yes=a.yes, is_interactive=is_interactive)
        if a.instances:
            instances = load_instances(a.instances, a.ids, limit)
            if a.ids and len(instances) != len(set(a.ids)):
                raise SystemExit("ERROR: not all --id are in " + a.instances)
        else:
            rows = fetch_rows(a.dataset or DEFAULT_DATASET, a.split or DEFAULT_SPLIT, a.ids, limit)
            instances = [Instance(r["instance_id"], r["repo"], r["base_commit"], r["problem_statement"], r) for r in rows]
        if not instances:
            raise SystemExit("ERROR: no instances selected")
        if a.net is None and not fake and is_interactive:
            a.net = plan.ask_net()
        spec = spec_from_args(a, tuple(i.instance_id for i in instances), trials)
        run_id = a.run_id or datetime.now().strftime("%Y%m%d-%H%M%S") + ("-fake" if spec.fake else "")
        run_dir = results / "swe" / run_id
        if run_dir.exists():
            raise SystemExit(f"ERROR: run folder exists (use --resume): {run_dir}")
        state = None

    keys = {} if spec.fake else check_keys(spec, env_vars)
    check_model_server(spec)
    will_score = not a.no_score and (a.score or not a.instances)
    client = None
    if spec.backend == "container":
        client = container.connect()
        check_free_disk(client)
        if not spec.fake and spec.net == "closed":
            container.check_network(client, spec.network)
        elif spec.net == "open" and spec.network:
            container.check_network_exists(client, spec.network)
        if will_score:
            warn_disk(client)
    workers, score_workers = ask_workers(is_interactive, client, a, will_score)

    model = runner.model_name(spec)
    remaining = None
    if state is not None:
        remaining = state.unfinished()
        if remaining == 0 and state.scored:
            print("nothing to do: the run is finished and scored")
            return 0
    print(plan.summary_text(spec, model, plan.estimate(spec, results, pricing, model, a.resume), remaining, workers))
    if is_interactive and not plan.confirm():
        print("Not started.")
        return 1

    jar = find_jar()
    jre = container.ensure_jre(results / "_cache") if spec.backend == "container" else None
    env = runner.Env(jar=jar, client=client, jre=jre, keys=keys, prune_after_agent=a.prune_images and not will_score)
    if state is None:
        state = runner.start_state(run_dir, spec, env, workers)
        write_rows([i.raw for i in instances], run_dir / "instances.jsonl")
    print(f"run {run_id}")
    try:
        code = runner.execute(state, instances, run_dir, results, env, workers, pricing)
    except KeyboardInterrupt:
        print(f"\ninterrupted. Resume with: jllm-swe --resume {run_id}")
        return 130
    if code == runner.EXIT_USAGE_LIMIT or code == runner.EXIT_INCOMPLETE:
        print(f"run is incomplete ({state.unfinished()} unfinished). Resume with: jllm-swe --resume {run_id}")
        return code
    if will_score:
        print("scoring (official harness)")
        scored = score_run(state, run_dir, results, score_workers)
        if a.prune_images and client is not None:
            for i in spec.instance_ids:
                container.remove_image(client, i)
        if not scored:
            return 1
    print(f"run folder: {run_dir}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
