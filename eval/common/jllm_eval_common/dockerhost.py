"""Which docker daemon the runners use, in one place. Order, first one that accepts a connection wins:

1. ``DOCKER_HOST``, when set;
2. the local docker: on Windows the Docker Desktop named pipe, then ``tcp://localhost:2375`` (for instance dockerd in
   WSL listening on localhost);
3. on Linux and macOS the socket files: ``/var/run/docker.sock``, then the per-user ones of Docker Desktop
   (``~/.docker/run/docker.sock``, ``~/.docker/desktop/docker.sock``).

``python -m jllm_eval_common.dockerhost`` prints the chosen endpoint (exit 1 and the tried ones on stderr when none
answers); the run scripts export it as ``DOCKER_HOST`` so every docker client they start talks to the same daemon.
"""

from __future__ import annotations

import os
import socket
import sys
from typing import Mapping
from urllib.parse import urlsplit

LOCALHOST_TCP = "tcp://localhost:2375"
UNIX_SOCKET = "unix:///var/run/docker.sock"
NPIPES = ("npipe:////./pipe/docker_engine", "npipe:////./pipe/dockerDesktopLinuxEngine")
USER_SOCKETS = ("~/.docker/run/docker.sock", "~/.docker/desktop/docker.sock")
CONNECT_TIMEOUT_SEC = 0.5


def is_unix() -> bool:
    return os.name != "nt"


def candidates(env: Mapping[str, str], unix: bool, windows: bool = False) -> list[str]:
    out: list[str] = []
    host = (env.get("DOCKER_HOST") or "").strip()
    if host:
        out.append(host)
    local = [*(NPIPES if windows else ()), LOCALHOST_TCP]
    if unix:
        local += [UNIX_SOCKET, *("unix://" + os.path.expanduser(p) for p in USER_SOCKETS)]
    out += [c for c in local if c not in out]
    return out


def _pipe_exists(path: str) -> bool:
    """True when the Windows named pipe exists (``os.path.exists`` cannot see pipes)."""
    if os.name != "nt":
        return False
    import ctypes

    return bool(ctypes.WinDLL("kernel32", use_last_error=True).WaitNamedPipeW(path, 1))


def reachable(uri: str) -> bool:
    """True when something accepts a connection at ``uri``. ``tcp``/``http(s)``, ``npipe`` (Windows) and ``unix`` are probed; other schemes
    (``ssh``) cannot be probed here and count as reachable: the docker client decides."""
    try:
        u = urlsplit(uri.strip())
    except ValueError:
        return False
    scheme = u.scheme.lower()
    if scheme in ("tcp", "http", "https"):
        if not u.hostname:
            return False
        try:
            with socket.create_connection((u.hostname, u.port or 2375), timeout=CONNECT_TIMEOUT_SEC):
                return True
        except (OSError, ValueError):
            return False
    if scheme == "npipe":  # npipe:////./pipe/name is the Windows pipe of that name
        return _pipe_exists(u.path.replace("/", chr(92)))
    if scheme == "unix":
        if not u.path or not os.path.exists(u.path) or not hasattr(socket, "AF_UNIX"):
            return False
        try:
            with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as s:
                s.settimeout(CONNECT_TIMEOUT_SEC)
                s.connect(u.path)
                return True
        except OSError:
            return False
    return bool(scheme)


def select(env: Mapping[str, str] | None = None, unix: bool | None = None) -> str:
    """The first reachable candidate. Each skipped one is reported on stderr; SystemExit listing every tried one when none answers."""
    env = os.environ if env is None else env
    tried = candidates(env, is_unix() if unix is None else unix, os.name == "nt")
    skipped: list[str] = []
    for uri in tried:
        if reachable(uri):
            if skipped:
                print(f"WARNING: docker daemon not used: {'; '.join(skipped)}; using {uri}", file=sys.stderr, flush=True)
            return uri
        skipped.append(f"{uri} is not reachable")
    raise SystemExit("ERROR: no docker daemon reachable: " + "; ".join(skipped)
                     + ". Set DOCKER_HOST, or start Docker (local or on tcp://localhost:2375).")


def main() -> int:
    try:
        print(select())
    except SystemExit as e:
        print(e, file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
