"""The jllm-cli jar: found, or built (tests skipped) when missing."""
from __future__ import annotations

import os
import shutil
import subprocess
from pathlib import Path

from jllm_eval_common.runinfo import find_jar, repo_root


def ensure_jar(log=print) -> Path:
    """``JLLM_CLI_JAR`` or the newest ``jllm-cli/target/jllm-cli-*-jllm.jar``; builds it with Maven when none exists."""
    try:
        return find_jar()
    except FileNotFoundError as missing:
        mvn = shutil.which("mvn")
        if not mvn:
            raise FileNotFoundError(f"{missing}; Maven (mvn) is not on PATH either") from missing
    root = repo_root()
    mvn_cmd = [mvn, "-q", "-B", "-pl", "jllm-cli", "-am", "package", "-DskipTests"]
    log("jllm-cli jar missing: " + " ".join(mvn_cmd[1:]))
    r = subprocess.run(mvn_cmd, cwd=root, capture_output=True, text=True)
    if r.returncode and "GraalJS" in r.stdout + r.stderr and "not set up" in r.stdout + r.stderr:
        setup_graal(root, mvn, log)
        r = subprocess.run(mvn_cmd, cwd=root, capture_output=True, text=True)
    if r.returncode:
        tail = "\n".join((r.stdout + r.stderr).strip().splitlines()[-12:])
        raise FileNotFoundError(f"the jar build failed (mvn exit {r.returncode})\n{tail}")
    return find_jar()


def setup_graal(root: Path, mvn: str, log=print) -> None:
    """Downloads the GraalJS libraries (community edition: no license terms to accept) with the repository's own setup script."""
    log("GraalJS not set up: downloading the community edition (scripts/setup, no build, no SQL drivers)")
    env = {**os.environ, "PATH": str(Path(mvn).parent) + os.pathsep + os.environ.get("PATH", "")}
    if os.name == "nt":
        cmd = ["powershell", "-NoProfile", "-File", str(root / "scripts/setup/setup.ps1"), "-Edition", "community", "-NoBuild", "-Sql", "none"]
    else:
        cmd = ["bash", str(root / "scripts/setup/setup.sh"), "--edition", "community", "--no-build", "--sql", "none"]
    r = subprocess.run(cmd, cwd=root, env=env, capture_output=True, text=True)
    if r.returncode:
        raise FileNotFoundError("GraalJS setup failed:\n" + "\n".join((r.stdout + r.stderr).strip().splitlines()[-12:]))
