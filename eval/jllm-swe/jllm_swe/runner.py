"""One jllm-cli run per instance and trial, in the instance container; ``predictions.jsonl`` per trial.

Run folder::

    run.json                       spec, run info, one row per finished (trial, instance)
    summary.md                     the report
    trial-N/predictions.jsonl      official SWE-bench format, one line per finished instance
    trial-N/instances/<id>/        jllm-result.json, cli-output.txt, patch.diff

A run is resumable: an instance counts as finished once its row is in ``run.json``; ``--resume`` runs the others.
"""

from __future__ import annotations

import json
import os
import re
import shlex
import shutil
import subprocess
import threading
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass, replace
from datetime import datetime
from pathlib import Path
from typing import Any

from jllm_eval_common.budget import Limits, RunBudget
from jllm_eval_common.report import RunInfo, TaskRow, write_summary
from jllm_eval_common.result import JllmResult, exit_code_meaning, read_result
from jllm_eval_common.runinfo import JllmParams, git_commit

from . import container, profile, workspace
from .instances import Instance
from .prompt import fake_prompt, issue_prompt
from .runspec import RunSpec

EXIT_OK = 0
EXIT_INCOMPLETE = 3  # instances left unfinished (run cost cap)
EXIT_USAGE_LIMIT = 75  # the provider refused: usage limit or quota; resume later

USAGE_LIMIT = re.compile(
    r"usage limit|limit reached|insufficient[_ ]quota|exceeded your .{0,40}(quota|limit)|credit balance|"
    r"quota (exceeded|exhausted|reached)|billing",
    re.IGNORECASE,
)
# A 429 counts as a quota stop only with these words: a plain per-minute rate limit is not one.
QUOTA_WORDS = re.compile(r"quota|credit|billing|usage limit|spend|budget|exhausted", re.IGNORECASE)
SETUP_OUTCOMES = ("setup_failed", "setup_error")
API_DOWN_STREAK = 3  # consecutive unanswered instances after which a run stops
API_FAILURE = "API call failed"  # the model clients' text when retries on a network error run out


def java_exe(env: dict[str, str] | None = None) -> str:
    env = os.environ if env is None else env
    home = env.get("JAVA_HOME")
    if home:
        for name in ("java.exe", "java"):
            p = Path(home) / "bin" / name
            if p.is_file():
                return str(p)
    return "java"


@dataclass(frozen=True)
class Prediction:
    instance_id: str
    model_name_or_path: str
    model_patch: str

    def to_json(self) -> str:
        return json.dumps(
            {"instance_id": self.instance_id, "model_name_or_path": self.model_name_or_path, "model_patch": self.model_patch}
        )


@dataclass(frozen=True)
class Attempt:
    prediction: Prediction
    result: JllmResult
    stderr: str = ""
    patch_bytes: int = 0
    patch_files: int = 0


@dataclass
class Env:
    """What is shared by every instance of a session."""

    jar: Path
    client: Any = None  # docker client (container backend)
    jre: container.Jre | None = None
    keys: dict[str, str] | None = None  # name -> value, from the environment of the runner; never written anywhere
    java: str | None = None  # host backend
    prune_after_agent: bool = False  # remove the instance image once its agent run ended (not when scoring follows: it needs it)


def model_name(spec: RunSpec) -> str:
    if spec.fake:
        return f"fake/{spec.fake}"
    return f"{spec.provider or 'default'}/{spec.model or ''}".rstrip("/")


def make_params(spec: RunSpec, settings_file: str, pricing: dict[str, float] | None = None, prompt_file: str | None = None) -> JllmParams:
    return JllmParams(
        limits=Limits(spec.max_turns, spec.timeout, spec.max_task_cost, spec.max_run_cost),
        provider="fake" if spec.fake else spec.provider,
        model=None if spec.fake else spec.model,
        base_url=spec.base_url,
        thinking=spec.thinking,
        pricing=pricing or {},
        settings_file=settings_file,
        system_prompt_file=prompt_file,
    )


def is_usage_limit(result: JllmResult, stderr: str) -> bool:
    """The provider refused for quota or usage reasons (not a plain per-minute rate limit): stop and resume later."""
    if result.completed:
        return False
    text = f"{result.error or ''}\n{stderr[-4000:]}"
    return bool(USAGE_LIMIT.search(text)) or ("429" in text and bool(QUOTA_WORDS.search(text)))


def priced(result: JllmResult, pricing: dict[str, float]) -> JllmResult:
    """The CLI has no price option (prices live in its provider settings), so a cost of 0 with tokens used is computed
    here from ``PRICE_*`` (USD per million tokens)."""
    u = result.usage
    if not pricing or result.cost_usd or not (u.input or u.output or u.cache_read or u.cache_creation):
        return result
    usd = (u.input * pricing.get("input", 0) + u.output * pricing.get("output", 0)
           + u.cache_read * pricing.get("cache-read", 0) + u.cache_creation * pricing.get("cache-write", 0)) / 1e6
    return replace(result, cost_usd=usd)


def _finish(result: JllmResult, rc: int | None, pricing: dict[str, float] | None = None) -> JllmResult:
    result = priced(result, pricing or {})
    if rc is None:
        return replace(result, outcome="timeout", error="hard timeout") if result.outcome == "missing" else result
    if not result.completed and result.error is None:
        result = replace(result, error=exit_code_meaning(rc))
    if result.denied_count:
        tools = ", ".join(sorted({d.tool for d in result.denied})) or "?"
        result = replace(result, outcome="setup_error", error=f"{result.denied_count} denied call(s) ({tools}): profile too narrow")
    return result


def _write_outputs(inst_dir: Path, result_json: bytes | None, stdout: str, stderr: str, patch: str) -> None:
    inst_dir.mkdir(parents=True, exist_ok=True)
    if result_json is not None:
        (inst_dir / "jllm-result.json").write_bytes(result_json)
    (inst_dir / "cli-output.txt").write_text(stdout + "\n--- stderr ---\n" + stderr, encoding="utf-8")
    (inst_dir / "patch.diff").write_text(patch, encoding="utf-8", newline="\n")


ACTIVE: set[container.InstanceContainer] = set()
ACTIVE_LOCK = threading.Lock()


def _env_for_cli(spec: RunSpec, keys: dict[str, str]) -> dict[str, str]:
    env = {
        "PATH": f"{container.CONDA_PATH}:{container.BASE_PATH}",
        "HOME": f"{container.JLLM_DIR}/home",
        "LANG": "C.UTF-8",
        "CONDA_DEFAULT_ENV": "testbed",
        "PYTHONDONTWRITEBYTECODE": "1",
        "GIT_TERMINAL_PROMPT": "0",
    }
    for name in container.key_env_names(spec.provider, spec.key_env):
        if name in keys:
            env[name] = keys[name]
    return env


def run_in_container(inst: Instance, spec: RunSpec, params: JllmParams, env: Env, inst_dir: Path, trial: int, prompt: str) -> Attempt:
    image = container.ensure_image(env.client, inst.instance_id)
    c = container.InstanceContainer(
        env.client,
        image,
        container.safe_name("jllm-swe", inst_dir.parents[2].name, f"t{trial}", inst.instance_id),
        memory=spec.memory,
        cpus=spec.cpus,
        network=spec.container_network,
    )
    with ACTIVE_LOCK:
        ACTIVE.add(c)
    try:
        c.start()
        c.put(
            container.tar_stream(
                dirs=("jllm", "jllm/out", "jllm/home"),
                files={"jllm/jllm-cli.jar": env.jar.read_bytes(), "jllm/settings.json": profile.SETTINGS_FILE.read_bytes(),
                       **({"jllm/system-prompt.md": Path(spec.system_prompt_file).read_bytes()} if spec.system_prompt_file else {})},
            )
        )
        assert env.jre is not None
        c.put(env.jre.tar)
        anchor = workspace.strip_history(c.git)
        workspace.check_history(c.git, inst.base_commit)

        cmd = [
            f"{container.JLLM_DIR}/jre/bin/java", f"-Xmx{spec.xmx}",
            f"-Djllm.home={container.JLLM_DIR}/home", f"-Duser.home={container.JLLM_DIR}/home",
            "-jar", f"{container.JLLM_DIR}/jllm-cli.jar", "--trust-project",
            *params.cli_args(container.REPO_DIR, f"{container.OUT_DIR}/result.json"), "--prompt", prompt,
        ]
        # The hard stop is slightly above the CLI's own --timeout, which should fire first.
        ran = c.sh("exec " + shlex.join(cmd), env=_env_for_cli(spec, env.keys or {}), timeout=spec.timeout + 60)
        if ran.rc is None:
            c.sh("pkill -f jllm-cli.jar; sleep 2; pkill -9 -f jllm-cli.jar; true", timeout=60)
        result_json = c.read(f"{container.OUT_DIR}/result.json")
        # the patch is taken also after a crash or a timeout
        patch = workspace.diff(c.git, anchor)
    finally:
        with ACTIVE_LOCK:
            ACTIVE.discard(c)
        c.remove()
        if env.prune_after_agent:
            container.remove_image(env.client, inst.instance_id)
    _write_outputs(inst_dir, result_json, ran.out, ran.err, patch)
    result = _finish(read_result(inst_dir / "jllm-result.json"), ran.rc, params.pricing)
    size, files = workspace.patch_stats(patch)
    return Attempt(Prediction(inst.instance_id, model_name(spec), patch), result, ran.err, size, files)


def run_on_host(inst: Instance, spec: RunSpec, params: JllmParams, env: Env, inst_dir: Path, prompt: str) -> Attempt:
    """Fake smoke runs on a local fixture only: the real-model path never gets here (see ``RunSpec``)."""
    git, anchor = workspace.prepare(spec.source.format(repo=inst.repo), inst.base_commit, inst_dir / "repo")
    home = inst_dir / "home"
    home.mkdir(exist_ok=True)
    cmd = [
        env.java or java_exe(), f"-Djllm.home={home}", f"-Duser.home={home}", "-jar", str(env.jar), "--trust-project",
        *params.cli_args(str(inst_dir / "repo"), str(inst_dir / "jllm-result.json")), "--prompt", prompt,
    ]
    rc: int | None
    try:
        p = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=spec.timeout + 60)
        rc, out, err = p.returncode, p.stdout, p.stderr
    except subprocess.TimeoutExpired as e:
        rc, out, err = None, (e.stdout or b"").decode("utf-8", "replace") if isinstance(e.stdout, bytes) else (e.stdout or ""), ""
    patch = workspace.diff(git, anchor)
    _write_outputs(inst_dir, None, out, err, patch)
    result = _finish(read_result(inst_dir / "jllm-result.json"), rc, params.pricing)
    size, files = workspace.patch_stats(patch)
    return Attempt(Prediction(inst.instance_id, model_name(spec), patch), result, err, size, files)


def run_instance(inst: Instance, trial: int, spec: RunSpec, env: Env, trial_dir: Path, pricing: dict[str, float] | None = None) -> Attempt:
    """Never raises for a failing agent run: failure is in the result. Setup problems come back as ``setup_failed``."""
    inst_dir = trial_dir / "instances" / inst.instance_id
    if inst_dir.exists():
        shutil.rmtree(inst_dir, ignore_errors=True)  # a previous, interrupted attempt: discarded
    inst_dir.mkdir(parents=True)
    try:
        prompt = fake_prompt(inst, spec.fake) if spec.fake else issue_prompt(inst)
        if spec.backend == "host":
            params = make_params(spec, str(profile.SETTINGS_FILE), pricing, spec.system_prompt_file)
            return run_on_host(inst, spec, params, env, inst_dir, prompt)
        params = make_params(spec, f"{container.JLLM_DIR}/settings.json", pricing, f"{container.JLLM_DIR}/system-prompt.md" if spec.system_prompt_file else None)
        return run_in_container(inst, spec, params, env, inst_dir, trial, prompt)
    except (RuntimeError, OSError, ValueError) as e:  # ContainerError is a RuntimeError
        msg = str(e)
        (inst_dir / "setup-error.txt").write_text(msg, encoding="utf-8")
        return Attempt(Prediction(inst.instance_id, model_name(spec), ""), JllmResult(outcome="setup_failed", error=msg))


# ---- state of a run

class RunState:
    """``run.json``: the spec, the run info and the rows of the finished instances. Thread-safe."""

    def __init__(self, path: Path, spec: RunSpec, info: dict[str, Any], rows: list[dict[str, Any]], scored: bool = False) -> None:
        self.path = path
        self.spec = spec
        self.info = info
        self.rows = rows
        self.scored = scored
        self.lock = threading.Lock()

    @classmethod
    def load(cls, run_dir: Path) -> RunState:
        d = json.loads((run_dir / "run.json").read_text(encoding="utf-8"))
        return cls(run_dir / "run.json", RunSpec.from_dict(d["spec"]), d["info"], d["rows"], bool(d.get("scored")))

    def save(self) -> None:
        tmp = self.path.with_suffix(".tmp")
        tmp.write_text(
            json.dumps({"spec": self.spec.to_dict(), "info": self.info, "scored": self.scored, "rows": self.rows}, indent=1),
            encoding="utf-8",
            newline="\n",
        )
        tmp.replace(self.path)

    @staticmethod
    def is_final(row: dict[str, Any]) -> bool:
        """A ``setup_failed`` row (Docker, disk, history check) is an infrastructure failure, not a result: a resume runs it again.
        So is a row whose model API never answered and left no patch: a server outage says nothing about the model."""
        if row["outcome"] == "setup_failed":
            return False
        return not (API_FAILURE in (row.get("error") or "") and not row.get("patch_bytes"))

    def finished(self) -> set[tuple[int, str]]:
        with self.lock:
            return {(r["trial"], r["task_id"]) for r in self.rows if self.is_final(r)}

    def unfinished(self) -> int:
        with self.lock:
            return max(0, len(self.spec.instance_ids) * self.spec.trials - sum(1 for r in self.rows if self.is_final(r)))

    def add(self, row: dict[str, Any]) -> None:
        with self.lock:
            self.rows = [r for r in self.rows if (r["trial"], r["task_id"]) != (row["trial"], row["task_id"])] + [row]
            self.save()

    def task_rows(self) -> list[TaskRow]:
        out = []
        for r in self.rows:
            passed = r["passed"]
            if self.scored:
                passed = {"resolved": True, "unresolved": False}.get(r.get("resolution") or "")
            out.append(
                TaskRow(
                    r["task_id"], passed, r["outcome"], r["turns"], r["cost_usd"], r["duration_ms"], tuple(r["over_cap"]),
                    r["error"], r["trial"], r["denied"], r["patch_bytes"], r["patch_files"],
                    r.get("tokens_in", 0), r.get("tokens_out", 0), r.get("cache_read", 0), r.get("cache_write", 0),
                )
            )
        return out


def make_row(inst: Instance, trial: int, a: Attempt, over: list[str]) -> dict[str, Any]:
    res = a.result
    return {
        "task_id": inst.instance_id,
        "trial": trial,
        "outcome": res.outcome,
        "turns": res.turns,
        "cost_usd": res.cost_usd,
        "duration_ms": res.duration_ms,
        "over_cap": over,
        "error": res.error,
        "denied": res.denied_count,
        # a non-empty patch is not a pass: this is the pre-scoring column
        "passed": None if res.outcome in SETUP_OUTCOMES else bool(a.prediction.model_patch.strip()),
        "patch_bytes": a.patch_bytes,
        "patch_files": a.patch_files,
        "tokens_in": res.usage.input,
        "tokens_out": res.usage.output,
        "cache_read": res.usage.cache_read,
        "cache_write": res.usage.cache_creation,
        "resolution": None,
    }


def trial_dir(run_dir: Path, trial: int) -> Path:
    return run_dir / f"trial-{trial}"


def rewrite_predictions(run_dir: Path, trials: int, order: list[str]) -> None:
    """Each ``predictions.jsonl`` deduplicated by instance_id (the last line wins), in instance order."""
    for t in range(1, trials + 1):
        f = trial_dir(run_dir, t) / "predictions.jsonl"
        if not f.is_file():
            continue
        by_id: dict[str, str] = {}
        for line in f.read_text(encoding="utf-8").splitlines():
            if line.strip():
                by_id[json.loads(line)["instance_id"]] = line
        f.write_text("".join(by_id[i] + "\n" for i in order if i in by_id), encoding="utf-8", newline="\n")


def run_info_params(spec: RunSpec, env: Env, workers: int, dataset_note: str = "") -> dict[str, Any]:
    d: dict[str, Any] = {
        "dataset": spec.dataset,
        "split": spec.split,
        "instances": list(spec.instance_ids),
        "trials": spec.trials,
        "limits": Limits(spec.max_turns, spec.timeout, spec.max_task_cost, spec.max_run_cost).to_dict(),
        "provider": "fake" if spec.fake else spec.provider,
        "model": None if spec.fake else spec.model,
        "thinking": spec.thinking or "provider default",
        "fake": spec.fake or "no",
        "backend": spec.backend,
        "network": spec.network_mode,
        "isolated": spec.fake is not None or spec.net == "closed",
        "workers": workers,
        "container": {"memory": spec.memory, "cpus": spec.cpus, "xmx": spec.xmx} if spec.backend == "container" else "host",
        "subagents": "denied (task tool)",
        "sha256": {
            "settings": profile.sha256_file(profile.SETTINGS_FILE),
            "jar": profile.sha256_file(env.jar),
            "system_prompt": profile.system_prompt_sha256(env.jar, Path(spec.system_prompt_file) if spec.system_prompt_file else None),
            **({"jre": env.jre.sha256, "jre_version": env.jre.version} if env.jre else {}),
        },
    }
    return d


def write_run_summary(results: Path, run_dir: Path, state: RunState) -> Path:
    spec = state.spec
    info = RunInfo(
        "swe",
        run_dir.name,
        state.info["date"],
        model_name(spec),
        state.info["commit"],
        state.info["params"],
        label="Resolved" if state.scored else "Patch",
        unfinished=state.unfinished(),
        capped=spec.capped,
        fake=bool(spec.fake),
    )
    return write_summary(results, info, state.task_rows())


def start_state(run_dir: Path, spec: RunSpec, env: Env, workers: int) -> RunState:
    run_dir.mkdir(parents=True, exist_ok=True)
    info = {
        "date": datetime.now().isoformat(timespec="seconds"),
        "commit": git_commit(),
        "params": run_info_params(spec, env, workers),
    }
    state = RunState(run_dir / "run.json", spec, info, [])
    state.save()
    return state


def execute(
    state: RunState,
    instances: list[Instance],
    run_dir: Path,
    results: Path,
    env: Env,
    workers: int = 1,
    pricing: dict[str, float] | None = None,
) -> int:
    """Runs the instances (and trials) that have no row yet. Returns an exit code: ``EXIT_OK``, ``EXIT_INCOMPLETE`` or
    ``EXIT_USAGE_LIMIT`` (the interrupted and the remaining instances stay unfinished; resume with ``--resume``)."""
    spec = state.spec
    by_id = {i.instance_id: i for i in instances}
    order = list(spec.instance_ids)
    budget = RunBudget(Limits(spec.max_turns, spec.timeout, spec.max_task_cost, spec.max_run_cost))
    for r in state.rows:
        budget.spent_usd += r["cost_usd"]
    done = state.finished()
    todo = [(t, by_id[i]) for t in range(1, spec.trials + 1) for i in order if (t, i) not in done]
    stop = threading.Event()  # usage limit or interrupt: start nothing more
    limit_hit: list[str] = []
    write_lock = threading.Lock()
    api_streak = [0]  # instances in a row that ended on an unanswered model API (guarded by write_lock)

    def job(trial: int, inst: Instance) -> None:
        if stop.is_set() or budget.exhausted:
            return
        tdir = trial_dir(run_dir, trial)
        try:
            a = run_instance(inst, trial, spec, env, tdir, pricing)
        except Exception as e:  # boundary of a worker thread: one broken instance must not end the run
            a = Attempt(Prediction(inst.instance_id, model_name(spec), ""), JllmResult(outcome="setup_failed", error=repr(e)))
        if stop.is_set() and a.result.outcome in SETUP_OUTCOMES + ("missing",):
            return  # interrupted: its partial result is discarded
        if is_usage_limit(a.result, a.stderr):
            limit_hit.append(f"{inst.instance_id}: {(a.result.error or a.stderr.strip()[-200:])}")
            stop.set()
            return
        over = budget.record(inst.instance_id, a.result)
        with write_lock:
            with (tdir / "predictions.jsonl").open("a", encoding="utf-8", newline="\n") as out:
                out.write(a.prediction.to_json() + "\n")
            row = make_row(inst, trial, a, over)
            state.add(row)
            # a model server that stays down would burn the whole batch at minutes per instance: stop after a streak
            api_streak[0] = 0 if state.is_final(row) else api_streak[0] + 1
            if api_streak[0] >= API_DOWN_STREAK and not stop.is_set():
                stop.set()
                print(f"model API unreachable for {API_DOWN_STREAK} instances in a row; run stopped: {row['error']}")

    ex =ThreadPoolExecutor(max_workers=max(1, workers))
    try:
        for t in range(1, spec.trials + 1):
            trial_dir(run_dir, t).mkdir(parents=True, exist_ok=True)
        futures = [ex.submit(job, t, i) for t, i in todo]
        for f in futures:
            f.result()
        ex.shutdown()
    except KeyboardInterrupt:
        stop.set()
        ex.shutdown(wait=False, cancel_futures=True)
        with ACTIVE_LOCK:
            active = list(ACTIVE)
        for c in active:
            try:
                c.remove()
            except container.ContainerError:
                pass
        write_run_summary(results, run_dir, state)
        raise
    rewrite_predictions(run_dir, spec.trials, order)
    write_run_summary(results, run_dir, state)
    if limit_hit:
        print("usage limit or quota reached; run stopped: " + limit_hit[0])
        return EXIT_USAGE_LIMIT
    return EXIT_OK if state.unfinished() == 0 else EXIT_INCOMPLETE
