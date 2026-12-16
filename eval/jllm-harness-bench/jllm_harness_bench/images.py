"""The two images, built on the daemon from in-memory contexts (nothing is bind-mounted).

agent   python 3.12 + git + sqlite3 + node 22 + ripgrep + pytest; the jar and the JRE are put into each container.
grader  upstream's ``docker/grader/Dockerfile`` unchanged, context = only the files it COPYs; tagged with the upstream commit.
"""
from __future__ import annotations

import io
import tarfile
from pathlib import Path

from .containers import ContainerError

AGENT_TAG = "jllm-hb-agent:1"
AGENT_DOCKERFILE = """\
FROM node:22-bookworm-slim AS node
FROM python:3.12-slim-bookworm
RUN apt-get update && apt-get install -y --no-install-recommends bash git ripgrep sqlite3 ca-certificates procps \\
    && rm -rf /var/lib/apt/lists/* \\
    && pip install --no-cache-dir pytest==8.3.5 PyYAML==6.0.2 \\
    && useradd -u 1000 -m -d /home/agent -s /bin/bash agent
COPY --from=node /usr/local/bin/node /usr/local/bin/node
ENV PYTHONDONTWRITEBYTECODE=1 GIT_TERMINAL_PROMPT=0
"""
GRADER_FILES = ("docker/grader/Dockerfile", "docker/grader/requirements.lock", "docker/grader/grade_entrypoint.py", "src/harnessbench/__init__.py")


def _context(files: dict[str, bytes]) -> io.BytesIO:
    buf = io.BytesIO()
    with tarfile.open(fileobj=buf, mode="w") as tar:
        for name, data in files.items():
            i = tarfile.TarInfo(name)
            i.size = len(data)
            tar.addfile(i, io.BytesIO(data))
    buf.seek(0)
    return buf


def grader_tag(upstream_commit: str) -> str:
    return f"jllm-hb-grader:{upstream_commit[:12]}"


def _have(client, tag: str) -> bool:
    import docker

    try:
        client.images.get(tag)
        return True
    except docker.errors.ImageNotFound:
        return False


def _build(client, tag: str, ctx: io.BytesIO, log, dockerfile: str = "Dockerfile") -> None:
    log(f"building image {tag} (first time only)")
    try:
        for ev in client.api.build(fileobj=ctx, custom_context=True, dockerfile=dockerfile, tag=tag, rm=True, decode=True):
            if isinstance(ev, dict) and ev.get("error"):
                raise ContainerError(f"build of {tag} failed: {ev['error']}")
    except Exception as e:  # boundary: docker/transport
        raise ContainerError(f"build of {tag} failed: {e}") from e


def ensure_agent_image(client, log=print) -> str:
    if not _have(client, AGENT_TAG):
        _build(client, AGENT_TAG, _context({"Dockerfile": AGENT_DOCKERFILE.encode()}), log)
    return AGENT_TAG


def ensure_grader_image(client, upstream: Path, commit: str, log=print) -> str:
    tag = grader_tag(commit)
    if not _have(client, tag):
        files = {n: (upstream / n).read_bytes() for n in GRADER_FILES}
        for p in sorted((upstream / "src" / "harnessbench" / "grading").rglob("*")):
            if p.is_file() and "__pycache__" not in p.parts and p.suffix != ".pyc":
                files[p.relative_to(upstream).as_posix()] = p.read_bytes()
        _build(client, tag, _context(files), log, "docker/grader/Dockerfile")
    return tag
