"""The agent runs inside the official SWE-bench instance container, never on the host.

The daemon may be remote (``DOCKER_HOST=tcp://...``): nothing is bind-mounted. Files go in with ``put_archive``, files
come out with ``get_archive``. The output of an exec is never read from the attached stream (a daemon reached through
``wslrelay`` returns it empty with exit code 0): every command writes its output and exit status into ``/jllm/out`` and
those files are read back.

Layout inside the container::

    /testbed             the repository at base_commit, environment installed (from the image)
    /jllm/jllm-cli.jar   the harness
    /jllm/jre/           Linux x64 Temurin JRE (cached on the runner side)
    /jllm/settings.json  the benchmark profile
    /jllm/home/          empty home: ``-Djllm.home`` and ``-Duser.home`` point here, so no ``~/.jllm`` is read
    /jllm/out/           result.json, cli-output.txt, exec logs
"""

from __future__ import annotations

import hashlib
import io
import re
import shlex
import tarfile
import time
import urllib.request
import uuid
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Mapping, NamedTuple

JRE_VERSION = "21.0.13.1+2"
JRE_URL = (
    "https://github.com/adoptium/temurin21-binaries/releases/download/jdk-21.0.13.1%2B2/"
    "OpenJDK21U-jre_x64_linux_hotspot_21.0.13.1_2.tar.gz"
)
JRE_SHA256 = "18f44fab9065217f3ba61d0eef8a7b5f3c3713aa7293001b0d4ac10ede3850f0"  # from the Adoptium API

NAMESPACE = "swebench"
ARCH = "x86_64"
JLLM_DIR = "/jllm"
OUT_DIR = "/jllm/out"
REPO_DIR = "/testbed"
# The environment the image activates through ~/.bashrc, which a non-interactive shell does not read.
CONDA_PATH = "/opt/miniconda3/envs/testbed/bin:/opt/miniconda3/bin"
BASE_PATH = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"

PROVIDER_KEYS = {
    "anthropic": "ANTHROPIC_API_KEY",
    "openai": "OPENAI_API_KEY",
    "openaiGpt62": "OPENAI_API_KEY",
    "gemini": "GEMINI_API_KEY",
    "grok": "GROK_API_KEY",
    "qwen": "QWEN_API_KEY",
}


class Exec(NamedTuple):
    rc: int | None  # None: timed out
    out: str
    err: str


class ContainerError(RuntimeError):
    """Docker-side failure: the instance is reported as ``setup_failed``."""


def instance_image_key(instance_id: str, namespace: str = NAMESPACE, arch: str = ARCH) -> str:
    """Name of the prebuilt instance image, as ``swebench`` makes it (``TestSpec.instance_image_key``)."""
    return f"{namespace}/sweb.eval.{arch}.{instance_id.lower()}:latest".replace("__", "_1776_")


def key_env_names(provider: str | None, extra: tuple[str, ...] = ()) -> list[str]:
    """Names of the environment variables that carry the provider key into the container (values are never recorded)."""
    names = ([PROVIDER_KEYS[provider]] if provider in PROVIDER_KEYS else []) + list(extra)
    return list(dict.fromkeys(names))


# ---- files in and out

def _add_dir(tar: tarfile.TarFile, name: str) -> None:
    info = tarfile.TarInfo(name)
    info.type = tarfile.DIRTYPE
    info.mode = 0o755
    info.mtime = int(time.time())
    tar.addfile(info)


def tar_stream(dirs: tuple[str, ...] = (), files: Mapping[str, bytes] | None = None, executable: tuple[str, ...] = ()) -> bytes:
    """An in-memory tar for ``put_archive('/')``: relative member names (``jllm/out``), directories first."""
    buf = io.BytesIO()
    with tarfile.open(fileobj=buf, mode="w") as tar:
        for d in dirs:
            _add_dir(tar, d)
        for name, data in (files or {}).items():
            info = tarfile.TarInfo(name)
            info.size = len(data)
            info.mode = 0o755 if name in executable else 0o644
            info.mtime = int(time.time())
            tar.addfile(info, io.BytesIO(data))
    return buf.getvalue()


def read_tar_member(chunks: Any) -> bytes:
    """Content of the one file inside the tar stream ``get_archive`` returns."""
    raw = b"".join(chunks)
    with tarfile.open(fileobj=io.BytesIO(raw)) as tar:
        for m in tar.getmembers():
            if m.isfile():
                f = tar.extractfile(m)
                return f.read() if f else b""
    return b""


@dataclass(frozen=True)
class Jre:
    tar: Path  # tar (not gz) of ``jllm/jre/...``, ready for put_archive('/')
    sha256: str  # of the downloaded Temurin tarball
    version: str = JRE_VERSION


def sha256_of(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def ensure_jre(cache_dir: Path, url: str = JRE_URL, sha256: str = JRE_SHA256) -> Jre:
    """The pinned Temurin JRE for Linux x64, downloaded once into ``cache_dir`` and checked against its checksum."""
    cache_dir.mkdir(parents=True, exist_ok=True)
    gz = cache_dir / url.rsplit("/", 1)[1]
    out = cache_dir / (gz.name + ".jllm.tar")
    if out.is_file() and gz.is_file() and sha256_of(gz) == sha256:
        return Jre(out, sha256)
    if not gz.is_file() or sha256_of(gz) != sha256:
        tmp = gz.with_suffix(".part")
        urllib.request.urlretrieve(url, tmp)  # noqa: S310 - fixed https URL, pinned checksum
        if sha256_of(tmp) != sha256:
            tmp.unlink(missing_ok=True)
            raise ContainerError(f"JRE download does not match the pinned checksum {sha256}")
        tmp.replace(gz)
    tmp_tar = out.with_suffix(".part")
    with tarfile.open(gz, "r:gz") as src, tarfile.open(tmp_tar, "w") as dst:
        for m in src.getmembers():
            parts = m.name.split("/", 1)  # drop the top folder (jdk-21...-jre)
            if len(parts) < 2 or not parts[1]:
                continue
            m.name = "jllm/jre/" + parts[1]
            if m.islnk():
                link = m.linkname.split("/", 1)
                m.linkname = "jllm/jre/" + link[1] if len(link) > 1 else m.linkname
            dst.addfile(m, src.extractfile(m) if m.isfile() else None)
    tmp_tar.replace(out)
    return Jre(out, sha256)


# ---- the daemon

def connect(host: str | None = None, timeout: int = 120):
    """A Docker SDK client on the daemon chosen by ``dockerhost.select()`` (x86_64 only: no ARM image builds)."""
    import docker

    from jllm_eval_common import dockerhost

    client = docker.DockerClient(base_url=host or dockerhost.select(), timeout=timeout)
    try:
        client.ping()
        arch = client.info().get("Architecture", "")
    except Exception as e:  # boundary: any docker/transport error
        raise ContainerError(f"docker daemon not usable: {e}") from e
    if arch not in ("x86_64", "amd64"):
        raise ContainerError(f"daemon architecture is {arch}: the SWE-bench images are x86_64")
    return client


def daemon_size(client) -> dict[str, int]:
    """CPUs, memory and Docker root of the daemon (``docker info``)."""
    info = client.info()
    return {"ncpu": int(info.get("NCPU") or 0), "mem_total": int(info.get("MemTotal") or 0), "root": info.get("DockerRootDir", "")}


def propose_workers(ncpu: int, mem_total: int) -> int:
    """``min(NCPU/2, MemTotal_GB/4)``, at least 1."""
    return max(1, min(ncpu // 2, int(mem_total / 2**30) // 4))


def free_disk_gb(client, root: str) -> float | None:
    """Free space of the Docker root in GB, read by a short-lived container; None when it cannot be read."""
    if not root:
        return None
    try:
        out = client.containers.run(
            "alpine", ["df", "-Pk", "/r"], volumes={root: {"bind": "/r", "mode": "ro"}}, remove=True, network_mode="none"
        )
        line = out.decode("utf-8", "replace").strip().splitlines()[-1].split()
        return int(line[3]) / 1024 / 1024
    except Exception:  # boundary: no alpine image, no pull, lossy output
        return None


def check_network_exists(client, name: str) -> None:
    try:
        client.networks.get(name)
    except Exception as e:  # boundary: not found, daemon error
        raise ContainerError(f"docker network '{name}' not found: {e}") from e


def check_network(client, name: str) -> None:
    """A real run needs a Docker network that is ``internal`` (no route out); the model endpoint is attached to it."""
    try:
        net = client.networks.get(name)
    except Exception as e:  # boundary: not found, daemon error
        raise ContainerError(f"docker network '{name}' not found: {e}") from e
    if not (net.attrs or {}).get("Internal"):
        raise ContainerError(
            f"docker network '{name}' is not internal: the container could reach the whole internet. Create it with "
            f"`docker network create --internal {name}` and attach the model endpoint (LiteLLM proxy) to it."
        )


def remove_image(client, instance_id: str) -> None:
    """Removes the instance image to free disk. Never fails: an image still in use (another trial, another worker) or
    already gone stays or is skipped."""
    try:
        client.images.remove(instance_image_key(instance_id), force=False)
    except Exception:  # boundary: in use, not found, daemon error; cleaning up is best effort
        pass


def ensure_image(client, instance_id: str) -> str:
    """The prebuilt instance image, pulled when missing."""
    import docker

    key = instance_image_key(instance_id)
    try:
        client.images.get(key)
        return key
    except docker.errors.ImageNotFound:
        pass
    repo, tag = key.rsplit(":", 1)
    try:
        # the SDK's images.pull() ignores errors inside the stream (disk full, registry limits) and then reports a 404
        for event in client.api.pull(repo, tag=tag, stream=True, decode=True):
            if isinstance(event, dict) and event.get("error"):
                raise ContainerError(f"image {key} cannot be pulled: {event['error']}")
        client.images.get(key)
    except docker.errors.DockerException as e:
        raise ContainerError(
            f"image {key} cannot be pulled ({e}); build it with python -m swebench.harness.prepare_images --namespace none"
        ) from e
    return key


def safe_name(*parts: str) -> str:
    return re.sub(r"[^A-Za-z0-9_.-]", "-", "-".join(parts))[:120]


class InstanceContainer:
    """One container per instance and trial. ``remove()`` is also the hard-timeout kill."""

    def __init__(self, client, image: str, name: str, *, memory: str = "4g", cpus: float = 2.0, network: str | None = None) -> None:
        self.client = client
        self.image = image
        self.name = name
        self.memory = memory
        self.cpus = cpus
        self.network = network  # None: network_mode=none
        self.container = None
        self._n = 0

    def start(self) -> None:
        import docker

        try:
            old = self.client.containers.get(self.name)
            old.remove(force=True)
        except docker.errors.NotFound:
            pass
        try:
            self.container = self.client.containers.create(
                self.image,
                command=["tail", "-f", "/dev/null"],
                name=self.name,
                user="root",
                mem_limit=self.memory,
                memswap_limit=self.memory,
                nano_cpus=int(self.cpus * 1e9),
                pids_limit=4096,
                network_mode=self.network or "none",
                labels={"jllm-swe": "1"},
                detach=True,
            )
            self.container.start()
        except docker.errors.DockerException as e:
            raise ContainerError(f"cannot start {self.image}: {e}") from e

    def put(self, data: bytes | Path) -> None:
        """Extracts a tar at ``/``."""
        assert self.container is not None
        if isinstance(data, Path):
            with data.open("rb") as f:
                ok = self.container.put_archive("/", f)
        else:
            ok = self.container.put_archive("/", data)
        if not ok:
            raise ContainerError("put_archive refused the files")

    def read(self, path: str) -> bytes | None:
        """A file of the container, None when it does not exist."""
        import docker

        assert self.container is not None
        try:
            chunks, _ = self.container.get_archive(path)
        except docker.errors.NotFound:
            return None
        return read_tar_member(chunks)

    def sh(self, script: str, *, env: Mapping[str, str] | None = None, timeout: float = 600, workdir: str = JLLM_DIR) -> Exec:
        """Runs ``bash -c script``. ``rc`` None: still running after ``timeout`` seconds.

        Stdout, stderr and the exit status travel through files in ``/jllm/out``; the environment (a key) is given to
        this exec only.
        """
        assert self.container is not None
        self._n += 1
        tag = f"{OUT_DIR}/x{self._n}-{uuid.uuid4().hex[:6]}"
        wrapped = f"( {script} ) > {tag}.out 2> {tag}.err; echo $? > {tag}.rc"
        api = self.client.api
        ex = api.exec_create(
            self.container.id, ["/bin/bash", "-c", wrapped], environment=dict(env or {}), workdir=workdir, user="root"
        )
        api.exec_start(ex["Id"], detach=True)
        deadline = time.monotonic() + timeout
        delay = 0.05
        timed_out = False
        while api.exec_inspect(ex["Id"]).get("Running"):
            if time.monotonic() > deadline:
                timed_out = True
                break
            time.sleep(delay)
            delay = min(delay * 2, 1.0)

        def text(ext: str) -> str:
            return (self.read(f"{tag}.{ext}") or b"").decode("utf-8", "replace")

        if timed_out:
            return Exec(None, text("out"), text("err"))
        rc = text("rc").strip()
        if not rc.lstrip("-").isdigit():
            raise ContainerError(f"exec wrote no exit status (the daemon or the container failed): {script[:80]}")
        return Exec(int(rc), text("out"), text("err"))

    def git(self, *args: str) -> str:
        """``git -C /testbed ARGS``: stdout; RuntimeError on a non-zero exit."""
        r = self.sh("git -C " + REPO_DIR + " " + " ".join(shlex.quote(a) for a in args), timeout=900)
        if r.rc != 0:
            raise RuntimeError(f"git {' '.join(args)} failed ({r.rc}): {r.err.strip()[:500]}")
        return r.out

    def remove(self) -> None:
        import docker

        if self.container is None:
            return
        try:
            self.container.remove(force=True, v=True)
        except docker.errors.NotFound:
            pass
        except docker.errors.DockerException as e:
            raise ContainerError(f"cannot remove container {self.name}: {e}") from e
        finally:
            self.container = None
