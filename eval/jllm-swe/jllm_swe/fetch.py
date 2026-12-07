"""SWE-bench instances from the dataset (needs ``datasets``); ``python -m jllm_swe.fetch`` writes them to a JSONL file."""

from __future__ import annotations

import argparse
import json
from pathlib import Path

from .runspec import DEFAULT_DATASET, DEFAULT_SPLIT


def fetch_rows(dataset: str, split: str, ids: list[str] | None = None, limit: int | None = None) -> list[dict]:
    """The rows of ``ids`` (all of them or SystemExit), else the first ``limit`` of the split in dataset order."""
    from datasets import load_dataset  # heavy import, only here

    rows = [dict(r) for r in load_dataset(dataset, split=split) if not ids or r["instance_id"] in ids]
    if ids:
        missing = set(ids) - {r["instance_id"] for r in rows}
        if missing:
            raise SystemExit(f"not in {dataset}: {', '.join(sorted(missing))}")
        rows.sort(key=lambda r: ids.index(r["instance_id"]))
    if limit is not None:
        rows = rows[:limit]
    return rows


def write_rows(rows: list[dict], out: Path) -> None:
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text("".join(json.dumps(r) + "\n" for r in rows), encoding="utf-8", newline="\n")


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(prog="jllm_swe.fetch")
    ap.add_argument("--dataset", default=DEFAULT_DATASET)
    ap.add_argument("--split", default=DEFAULT_SPLIT)
    ap.add_argument("--id", action="append", dest="ids")
    ap.add_argument("--limit", type=int)
    ap.add_argument("--out", required=True)
    a = ap.parse_args(argv)
    if not a.ids and a.limit is None:
        raise SystemExit("give --limit or --id: the whole dataset is never fetched by default")
    rows = fetch_rows(a.dataset, a.split, a.ids, a.limit)
    write_rows(rows, Path(a.out))
    print(f"{len(rows)} instances -> {a.out}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
