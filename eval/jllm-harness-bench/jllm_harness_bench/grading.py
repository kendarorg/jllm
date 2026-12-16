"""Grading with upstream's grader image, from a workspace tar (no bind mounts: named volumes filled with put_archive).

The mutation report (protected paths, undeclared changes, symlinks) is made here from the seed and the final workspace, with
upstream's own ``oracle_contract`` functions, and handed to the grader as ``/grader-control/workspace-mutation.json``.
"""
from __future__ import annotations

import hashlib
import io
import json
import stat
import sys
import tarfile
import uuid
from pathlib import Path
from typing import Any

from .containers import ContainerError
from .tasks import Task

IGNORED = frozenset({"__pycache__", ".pytest_cache", ".ruff_cache"})


def _oracle(upstream: Path):
    src = str(upstream / "src")
    if src not in sys.path:
        sys.path.insert(0, src)
    from harnessbench.grading import oracle_contract

    return oracle_contract


def manifest_from_tar(data: bytes, prefix: str = "workspace") -> dict[str, dict[str, Any]]:
    """Same manifest as upstream's ``workspace_manifest`` (``rglob`` order, ignored parts, kinds), read from a tar."""
    out: dict[str, dict[str, Any]] = {}
    with tarfile.open(fileobj=io.BytesIO(data)) as tar:
        for m in sorted(tar.getmembers(), key=lambda m: m.name):
            parts = Path(m.name).parts
            if not parts or parts[0] != prefix or len(parts) == 1:
                continue
            rel = parts[1:]
            if any(p in IGNORED for p in rel) or rel[-1].endswith(".pyc"):
                continue
            name = "/".join(rel)
            if m.isdir():
                out[name + "/"] = {"kind": "directory"}
            elif m.isreg():
                f = tar.extractfile(m)
                body = f.read() if f else b""
                out[name] = {"kind": "file", "sha256": hashlib.sha256(body).hexdigest(), "size": len(body)}
            elif m.issym():
                out[name] = {"kind": "symlink", "target": m.linkname}
            else:
                out[name] = {"kind": "special", "mode": stat.S_IFMT(m.mode) or 0}
    return dict(sorted(out.items()))


def mutation_report(upstream: Path, task: Task, before: dict, after: dict) -> dict[str, Any]:
    oc = _oracle(upstream)
    report = oc.workspace_mutation_report(before, after, contract=task.meta.get("mutation_contract"), protected_paths=set(before))
    report["final_workspace_sha256"] = oc.manifest_sha256(after)
    report["final_workspace_entry_count"] = len(after)
    return report


def _tar_of(files: dict[str, bytes], dirs: tuple[str, ...] = ()) -> bytes:
    buf = io.BytesIO()
    with tarfile.open(fileobj=buf, mode="w") as tar:
        for d in dirs:
            i = tarfile.TarInfo(d)
            i.type, i.mode = tarfile.DIRTYPE, 0o755
            tar.addfile(i)
        for n, b in files.items():
            i = tarfile.TarInfo(n)
            i.size, i.mode = len(b), 0o644
            tar.addfile(i, io.BytesIO(b))
    return buf.getvalue()


def _hidden_tar(task: Task) -> bytes:
    buf = io.BytesIO()
    with tarfile.open(fileobj=buf, mode="w") as tar:
        for p in sorted(task.dir.rglob("*")):
            rel = p.relative_to(task.dir)
            if "__pycache__" in rel.parts or p.suffix == ".pyc" or p.is_symlink():
                continue
            i = tarfile.TarInfo(rel.as_posix())
            if p.is_dir():
                i.type, i.mode = tarfile.DIRTYPE, 0o755
                tar.addfile(i)
            elif p.is_file():
                b = p.read_bytes()
                i.size, i.mode = len(b), 0o644
                tar.addfile(i, io.BytesIO(b))
    return buf.getvalue()


def grade(client, image: str, upstream: Path, task: Task, workspace_tar: bytes, before: dict, after: dict, run_tag: str) -> dict[str, Any]:
    """Runs the grader on the final workspace; returns upstream's result object plus ``mutation``."""
    import docker

    report = mutation_report(upstream, task, before, after)
    tag = f"jllm-hb-{run_tag}-{uuid.uuid4().hex[:6]}"
    vols = {k: f"{tag}-{k}" for k in ("workspace", "runtime", "grader-control", "hidden")}
    helper = None
    try:
        for v in vols.values():
            client.volumes.create(v)
        mounts = {vols[k]: {"bind": f"/{k}", "mode": "rw"} for k in vols}
        helper = client.containers.create(image, entrypoint=["sleep", "600"], user="root", volumes=mounts, network_mode="none")
        helper.start()
        for path, data in (("/", workspace_tar), ("/", _tar_of({}, ("runtime",))),
                           ("/", _tar_of({"grader-control/workspace-mutation.json": json.dumps(report).encode()})),
                           ("/", _hidden_tar_as(task))):
            if not helper.put_archive(path, data):
                raise ContainerError("put_archive refused (grader volumes)")
        helper.remove(force=True)
        helper = None
        ro = {v: {"bind": f"/{k}", "mode": "ro"} for k, v in vols.items()}
        env = {
            "HARNESSBENCH_TASK_ID": task.task_id,
            "HARNESSBENCH_REQUIRED_ARTIFACTS": json.dumps(task.required_artifacts),
            "HARNESSBENCH_MUTATION_REPORT": "workspace-mutation.json",
            "HARNESSBENCH_ORACLE_MODULE": "",
            "HARNESSBENCH_ORACLE_SPEC": "",
            "HARNESSBENCH_OUTCOME_TEST": str(task.meta.get("outcome_test") or ""),
            "HARNESSBENCH_CASES_JSON": task.cases_json,
            "HARNESSBENCH_SEMANTIC_JUDGE_JSON": "",
            "GIT_CONFIG_COUNT": "1", "GIT_CONFIG_KEY_0": "safe.directory", "GIT_CONFIG_VALUE_0": "*",
            "PYTHONDONTWRITEBYTECODE": "1",
        }
        c = client.containers.create(
            image, user="1000:1000", network_mode="none", read_only=True, cap_drop=["ALL"], security_opt=["no-new-privileges:true"],
            mem_limit="512m", nano_cpus=int(1e9), pids_limit=128, tmpfs={"/tmp": "rw,noexec,nosuid,size=64m"}, volumes=ro,
            environment=env, detach=True,
        )
        try:
            c.start()
            rc = c.wait(timeout=330).get("StatusCode")
            out = c.logs(stdout=True, stderr=False).decode("utf-8", "replace")
            err = c.logs(stdout=False, stderr=True).decode("utf-8", "replace")
        finally:
            c.remove(force=True)
        if rc != 0:
            raise ContainerError(f"grader exited {rc}: {err.strip()[-600:]}")
        result = json.loads(out.strip().splitlines()[-1])
        result["mutation"] = {k: report[k] for k in ("complete", "safe", "unexpected_created", "unexpected_modified", "unexpected_deleted",
                                                    "protected_modified", "protected_deleted", "unsafe_entries")}
        return result
    except (docker.errors.DockerException, ValueError, OSError) as e:
        raise ContainerError(f"grading failed: {e}") from e
    finally:
        if helper is not None:
            try:
                helper.remove(force=True)
            except docker.errors.DockerException:
                pass
        for v in vols.values():
            try:
                client.volumes.get(v).remove(force=True)
            except docker.errors.DockerException:
                pass


def _hidden_tar_as(task: Task) -> bytes:
    """The task package under ``hidden/``."""
    src = _hidden_tar(task)
    out = io.BytesIO()
    with tarfile.open(fileobj=io.BytesIO(src)) as a, tarfile.open(fileobj=out, mode="w") as b:
        d = tarfile.TarInfo("hidden")
        d.type, d.mode = tarfile.DIRTYPE, 0o755
        b.addfile(d)
        for m in a.getmembers():
            m.name = "hidden/" + m.name
            b.addfile(m, a.extractfile(m) if m.isreg() else None)
    return out.getvalue()
