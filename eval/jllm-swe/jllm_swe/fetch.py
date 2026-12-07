"""``python -m jllm_swe.fetch``: writes SWE-bench instances to a JSONL file (needs the ``score`` extra: ``datasets``)."""

from __future__ import annotations

import argparse
import json
from pathlib import Path


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(prog="jllm_swe.fetch")
    ap.add_argument("--dataset", default="princeton-nlp/SWE-bench_Lite")
    ap.add_argument("--split", default="test")
    ap.add_argument("--id", action="append", dest="ids")
    ap.add_argument("--limit", type=int)
    ap.add_argument("--out", required=True)
    a = ap.parse_args(argv)

    from datasets import load_dataset  # heavy import, only here

    rows = [dict(r) for r in load_dataset(a.dataset, split=a.split) if not a.ids or r["instance_id"] in a.ids]
    if a.ids:
        missing = set(a.ids) - {r["instance_id"] for r in rows}
        if missing:
            raise SystemExit(f"not in {a.dataset}: {', '.join(sorted(missing))}")
    if a.limit is not None:
        rows = rows[: a.limit]
    out = Path(a.out)
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text("".join(json.dumps(r) + "\n" for r in rows), encoding="utf-8", newline="\n")
    print(f"{len(rows)} instances -> {out}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
