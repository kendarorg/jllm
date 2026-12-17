"""One task: agent container -> final workspace tar -> grader. Output files per task under ``tasks/<id>/``."""
from __future__ import annotations

import io
import json
import re
import shlex
import tarfile
import threading
from dataclasses import dataclass, field, replace
from pathlib import Path
from typing import Any

from jllm_eval_common.result import JllmResult, Usage, exit_code_meaning, read_result

from . import containers as ct
from . import mini
from . import opencode as oc
from .grading import grade, manifest_from_tar
from .tasks import Task, dir_tar

SETTINGS = Path(__file__).resolve().parents[1] / "settings.json"
ACTIVE: set[ct.InstanceContainer] = set()


@dataclass
class Env:
    client: Any
    jar: Path
    jre: ct.Jre
    agent_image: str
    grader_image: str
    upstream: Path
    upstream_commit: str
    keys: dict[str, str]
    provider: str | None
    model: str | None
    base_url: str | None
    thinking: str | None
    max_turns: int
    timeout: int | None  # None: the task's own timeout_sec
    memory: str = "4g"
    cpus: float = 2.0
    xmx: str = "1g"
    fake: bool = False
    pricing: dict[str, float] = field(default_factory=dict)
    run_tag: str = "run"
    agent: str = "jllm"  # "opencode" or "mini"
    oc_tar: bytes = b""
    score_sem: threading.Semaphore = field(default_factory=lambda: threading.Semaphore(2))  # --score-workers


# The provider refused for quota or usage reasons (not a plain per-minute rate limit): the run stops, to resume later.
USAGE_LIMIT = re.compile(
    r"usage limit|limit reached|insufficient[_ ]quota|exceeded your .{0,40}(quota|limit)|credit balance|"
    r"quota (exceeded|exhausted|reached)|billing",
    re.IGNORECASE,
)
# A 429 counts as a quota stop only with these words.
QUOTA_WORDS = re.compile(r"quota|credit|billing|usage limit|spend|budget|exhausted", re.IGNORECASE)


def is_usage_limit(cli: JllmResult, stderr: str) -> bool:
    if cli.completed:
        return False
    text = f"{cli.error or ''}\n{stderr[-4000:]}"
    return bool(USAGE_LIMIT.search(text)) or ("429" in text and bool(QUOTA_WORDS.search(text)))


@dataclass
class TrialResult:
    task_id: str
    cli: JllmResult
    stderr: str
    grade: dict[str, Any] | None
    error: str | None  # infrastructure failure (not a score)

    @property
    def score(self) -> float | None:
        return None if self.grade is None else float(self.grade.get("outcome_score", 0.0))

    @property
    def passed(self) -> bool | None:
        return None if self.grade is None else bool(self.grade.get("task_success"))


def fake_prompt() -> str:
    """No model: one canned reply and stop (proves the plumbing and the zero score of an untouched workspace)."""
    return '!cannedlist [{"text":"ok","stopReason":"end_turn"},{"text":"done","stopReason":"end_turn"}]'


def drop_harness_state(data: bytes) -> bytes:
    """The final workspace without ``.jllm/`` (history and scratchpad the harness keeps in the project dir; as in jllm-swe)."""
    out = io.BytesIO()
    with tarfile.open(fileobj=io.BytesIO(data)) as a, tarfile.open(fileobj=out, mode="w") as b:
        for m in a.getmembers():
            if m.name in ("workspace/.jllm", "workspace/.opencode") or m.name.startswith(("workspace/.jllm/", "workspace/.opencode/")):
                continue
            b.addfile(m, a.extractfile(m) if m.isreg() else None)
    return out.getvalue()


def _read_tree(c: ct.InstanceContainer, path: str) -> bytes:
    assert c.container is not None
    chunks, _ = c.container.get_archive(path)
    return b"".join(chunks)


def _prepare(c: ct.InstanceContainer, seed_tar: bytes, extra_dirs: tuple[str, ...]) -> None:
    r = c.sh("chmod -R a+rwX /jllm/out /jllm/home /runtime /workspace " + " ".join("/" + d for d in extra_dirs)
             + " && chown -R 1000:1000 /workspace /runtime /jllm/out /jllm/home " + " ".join("/" + d for d in extra_dirs), timeout=120)
    if r.rc != 0:
        raise ct.ContainerError(f"prepare failed: {r.err.strip()[:300]}")


def _run_opencode(env: Env, c: ct.InstanceContainer, seed_tar: bytes, prompt: str, timeout: int) -> ct.Exec:
    c.put(ct.tar_stream(dirs=("jllm", "jllm/out", "jllm/home", "runtime", "opencode", "opencode/home"),
                        files={"opencode/prompt.txt": prompt.encode("utf-8")}))
    c.put(env.oc_tar)
    c.put(seed_tar)
    _prepare(c, seed_tar, ("opencode",))
    cfg = oc.build_config(env.provider, env.model or "", env.base_url)
    ex = c.sh(oc.command(env.provider, env.model or "", env.base_url), env=oc.run_env(cfg, env.keys, env.base_url),
              timeout=timeout + 90, workdir="/workspace", user="1000")
    if ex.rc is None:
        c.sh("pkill -f /opencode/opencode", timeout=30)
    return ex


def _run_jllm(env: Env, c: ct.InstanceContainer, seed_tar: bytes, prompt: str, timeout: int) -> ct.Exec:
    c.put(ct.tar_stream(dirs=("jllm", "jllm/out", "jllm/home", "runtime"),
                        files={"jllm/jllm-cli.jar": env.jar.read_bytes(), "jllm/settings.json": SETTINGS.read_bytes()}))
    c.put(env.jre.tar)
    c.put(seed_tar)
    _prepare(c, seed_tar, ())
    args = ["--trust-project", "--mode", "auto", "--sandbox", "none", "--workdir", "/workspace", "--settings", "/jllm/settings.json",
            "--max-turns", str(env.max_turns), "--timeout", str(timeout), "--json-result", "/jllm/out/result.json"]
    if env.fake:
        args += ["--provider", "fake"]
    else:
        args += ["--provider", env.provider or "", "--model", env.model or ""]
        if env.base_url:
            args += ["--base-url", env.base_url]
        if env.thinking:
            args += ["--thinking", env.thinking]
    for k, v in env.pricing.items():
        args += [f"--pricing.{k}-per-million", repr(float(v))]
    cmd = ["/jllm/jre/bin/java", f"-Xmx{env.xmx}", "-Djllm.home=/jllm/home", "-Duser.home=/jllm/home", "-jar", "/jllm/jllm-cli.jar",
           *args, "--prompt", prompt]
    cenv = {"HOME": "/jllm/home", "LANG": "C.UTF-8", "PYTHONDONTWRITEBYTECODE": "1", "GIT_TERMINAL_PROMPT": "0",
            "GIT_CONFIG_GLOBAL": "/jllm/home/gitconfig"}
    for name in ct.key_env_names(env.provider):
        if name in env.keys:
            cenv[name] = env.keys[name]
    ex = c.sh("exec " + shlex.join(cmd), env=cenv, timeout=timeout + 90, workdir="/workspace", user="1000")
    if ex.rc is None:
        c.sh("pkill -f jllm-cli.jar", timeout=30)
    return ex


def opencode_result(ex: ct.Exec, tok: dict[str, int]) -> JllmResult:
    """Result of an opencode run (it writes no result file): outcome from the exit code, usage from the event stream."""
    outcome = "missing" if ex.rc is None else ("completed" if ex.rc == 0 else f"exit_{ex.rc}")
    return JllmResult(outcome=outcome, turns=tok["steps"], usage=Usage(input=tok["input"], output=tok["output"],
                      cache_read=tok["cache_read"], cache_creation=tok["cache_creation"]))


def _run_mini(env: Env, c: ct.InstanceContainer, seed_tar: bytes, prompt: str, timeout: int) -> ct.Exec:
    c.put(ct.tar_stream(dirs=("jllm", "jllm/out", "jllm/home", "runtime", "mini", "mini/home", "mini/home/cfg"),
                        files={"mini/task.txt": prompt.encode("utf-8")}))
    c.put(seed_tar)
    _prepare(c, seed_tar, ("mini",))
    ex = c.sh(mini.command(env.provider, env.model or "", env.max_turns, env.base_url), env=mini.run_env(env.keys),
              timeout=timeout + 90, workdir="/workspace", user="1000")
    if ex.rc is None:
        c.sh("pkill -f bin/mini", timeout=30)
    return ex


def run_task(env: Env, task: Task, out_dir: Path, trial: int) -> TrialResult:
    out_dir.mkdir(parents=True, exist_ok=True)
    timeout = env.timeout or task.timeout_sec
    c = ct.InstanceContainer(env.client, env.agent_image, ct.safe_name("jllm-hb", env.run_tag, f"t{trial}", task.task_id),
                             memory=env.memory, cpus=env.cpus, network="bridge")
    ACTIVE.add(c)
    seed_tar = dir_tar(task.seed_dir(), "workspace")
    prompt = fake_prompt() if env.fake else task.prompt()
    cli, stderr, workspace_tar = JllmResult(outcome="setup_failed"), "", b""
    try:
        c.start()
        if env.agent == "opencode":
            ex = _run_opencode(env, c, seed_tar, prompt, timeout)
        elif env.agent == "mini":
            ex = _run_mini(env, c, seed_tar, prompt, timeout)
        else:
            ex = _run_jllm(env, c, seed_tar, prompt, timeout)
        if env.agent == "opencode":
            events = (c.read(oc.EVENTS_FILE) or b"").decode("utf-8", "replace")
            (out_dir / "opencode-events.jsonl").write_text(events, encoding="utf-8")
            cli = opencode_result(ex, oc.parse_events(events))
        elif env.agent == "mini":
            traj = (c.read(mini.TRAJ_FILE) or b"").decode("utf-8", "replace")
            (out_dir / "mini-traj.json").write_text(traj, encoding="utf-8")
            cli = opencode_result(ex, mini.parse_traj(traj))
        else:
            raw = c.read("/jllm/out/result.json")
            if raw is not None:
                (out_dir / "jllm-result.json").write_bytes(raw)
            cli = read_result(out_dir / "jllm-result.json")
        stderr = ex.err
        (out_dir / "cli-output.txt").write_text(ex.out + "\n--- stderr ---\n" + ex.err, encoding="utf-8")
        if ex.rc is None and cli.outcome == "missing":
            cli = JllmResult(outcome="timeout", error="hard timeout")
        elif not cli.completed and cli.error is None and ex.rc:
            cli = replace(cli, error=exit_code_meaning(ex.rc))
        workspace_tar = drop_harness_state(_read_tree(c, "/workspace"))
    except (ct.ContainerError, OSError) as e:
        return TrialResult(task.task_id, cli, stderr, None, f"agent stage: {e}")
    finally:
        try:
            c.remove()
        except ct.ContainerError:
            pass
        ACTIVE.discard(c)
    (out_dir / "workspace.tar").write_bytes(workspace_tar)
    try:
        with env.score_sem:
            g = grade(env.client, env.grader_image, env.upstream, task, workspace_tar,
                      manifest_from_tar(seed_tar), manifest_from_tar(workspace_tar), env.run_tag)
    except ct.ContainerError as e:
        return TrialResult(task.task_id, cli, stderr, None, f"grader: {e}")
    (out_dir / "grade.json").write_text(json.dumps(g, indent=2, sort_keys=True), encoding="utf-8")
    return TrialResult(task.task_id, cli, stderr, g, None)
