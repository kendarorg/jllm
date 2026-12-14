"""What a run is: the parameters that fix its result. Stored in ``run.json``; a resume must not change them."""

from __future__ import annotations

from dataclasses import asdict, dataclass, field, fields
from typing import Any

DEFAULT_DATASET = "MariusHobbhahn/swe-bench-verified-mini"  # SWE-bench Verified Mini: 50 tasks
DEFAULT_SPLIT = "test"
DEFAULT_MAX_TURNS = 50
DEFAULT_TIMEOUT = 1800
THINKING_LEVELS = ("minimal", "low", "medium", "high")


@dataclass(frozen=True)
class RunSpec:
    instance_ids: tuple[str, ...]
    dataset: str = DEFAULT_DATASET
    split: str = DEFAULT_SPLIT
    trials: int = 1
    provider: str | None = None
    model: str | None = None
    base_url: str | None = None
    thinking: str | None = None  # minimal|low|medium|high; None: the provider's own default
    max_turns: int = DEFAULT_MAX_TURNS
    timeout: int = DEFAULT_TIMEOUT
    max_task_cost: float | None = None
    max_run_cost: float | None = None
    fake: str | None = None  # None, "gold", "noop" or "edits"
    backend: str = "container"  # "container", or "host" (fake runs on a local fixture only)
    source: str = "https://github.com/{repo}.git"  # host backend: clone source
    network: str | None = None  # container backend: docker network; closed: internal, model endpoint only; open: optional, default "bridge"
    net: str = "closed"  # "closed": no route out except the model endpoint; "open": full internet, not isolated
    memory: str = "4g"
    cpus: float = 2.0
    xmx: str = "1g"
    system_prompt_file: str | None = None  # appended to the system prompt (host path); copied into the container
    system_prompt_sha256: str | None = None  # of that file, fixed at the start: a resume must see the same text
    key_env: tuple[str, ...] = field(default=())  # extra names of environment variables handed to the CLI

    def __post_init__(self) -> None:
        if self.trials < 1:
            raise ValueError("trials must be at least 1")
        if self.fake and self.trials != 1:
            raise ValueError("fake runs have one trial: the fake provider is deterministic")
        if self.thinking is not None and self.thinking not in THINKING_LEVELS:
            raise ValueError(f"unknown thinking {self.thinking!r}: {', '.join(THINKING_LEVELS)}")
        if self.backend not in ("container", "host"):
            raise ValueError(f"unknown backend {self.backend!r}")
        if self.backend == "host" and not self.fake:
            raise ValueError("a run with a real model needs the container backend: the host has no jail")
        if self.net not in ("closed", "open"):
            raise ValueError(f"unknown net {self.net!r}: closed or open")
        if self.backend == "container" and not self.fake and self.net == "closed" and not self.network:
            raise ValueError(
                "a closed-network run with a real model needs --network: an internal docker network where only the model endpoint is reachable (or --net open)"
            )

    @property
    def capped(self) -> bool:
        return self.max_task_cost is not None or self.max_run_cost is not None

    @property
    def network_mode(self) -> str:
        if self.fake:
            return "none"
        return "open (internet reachable, not isolated)" if self.net == "open" else "model-endpoint-only"

    @property
    def container_network(self) -> str | None:
        """Docker network of the agent container; None: ``network_mode=none``."""
        if self.fake:
            return None
        return (self.network or "bridge") if self.net == "open" else self.network

    def to_dict(self) -> dict[str, Any]:
        d = asdict(self)
        d["instance_ids"] = list(self.instance_ids)
        d["key_env"] = list(self.key_env)
        return d

    @classmethod
    def from_dict(cls, d: dict[str, Any]) -> RunSpec:
        known = {f.name for f in fields(cls)}
        d = {k: v for k, v in d.items() if k in known}
        d["instance_ids"] = tuple(d["instance_ids"])
        d["key_env"] = tuple(d.get("key_env") or ())
        return cls(**d)

    def mismatches(self, other: RunSpec) -> list[str]:
        """Names of the parameters that differ."""
        a, b = self.to_dict(), other.to_dict()
        return [k for k in a if a[k] != b[k]]
