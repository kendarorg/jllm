"""Score a mini-SWE-agent output directory with the official SWE-bench harness and write summary.md.

Reads OUT/preds.json (instance_id -> {model_patch, ...}) and the per-instance trajectories, runs
swebench.harness.run_evaluation (cache_level env, as jllm-swe) and reports resolved count and tokens.
"""
import argparse
import json
import subprocess
import sys
from pathlib import Path


def tokens(traj: Path) -> dict:
    """Sum token usage over the messages of a trajectory (fields differ between versions: best effort).

    A ``tokens.json`` next to it (opencode runs) already holds the totals."""
    t = {"input": 0, "output": 0, "cache_read": 0, "cache_creation": 0}
    flat = traj.parent / "tokens.json"
    if flat.is_file():
        try:
            d = json.loads(flat.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            return t
        return {k: int(d.get(k) or 0) for k in t}
    try:
        data = json.loads(traj.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return t
    for m in data.get("messages", []):
        u = (m.get("extra", {}).get("response", {}) or {}).get("usage") or m.get("usage") or {}
        # litellm reports OpenAI-style usage: prompt_tokens already includes the cached and the cache-written tokens
        prompt = u.get("prompt_tokens") or u.get("input_tokens") or 0
        d = u.get("prompt_tokens_details") or {}
        read = d.get("cached_tokens") or u.get("cache_read_input_tokens") or 0
        created = u.get("cache_creation_input_tokens") or d.get("cache_creation_tokens") or 0
        t["input"] += max(prompt - read - created, 0)
        t["output"] += u.get("completion_tokens") or u.get("output_tokens") or 0
        t["cache_read"] += read
        t["cache_creation"] += created
    return t


def prune(ids: list[str]) -> None:
    """Remove the instance images (best effort, in-use ones stay), as jllm-swe does with --prune-images."""
    from jllm_swe import container

    client = container.connect()
    for i in ids:
        container.remove_image(client, i)
    print(f"pruned instance images: {len(ids)}")


def main() -> int:
    p = argparse.ArgumentParser()
    p.add_argument("--out", required=True)
    p.add_argument("--dataset", required=True)
    p.add_argument("--split", default="test")
    p.add_argument("--model", required=True)
    p.add_argument("--agent", default="mini-SWE-agent", help="name in the summary title")
    p.add_argument("--workers", type=int, default=1)
    p.add_argument("--prune", action="store_true", help="remove the instance images after scoring")
    p.add_argument("--prune-only", action="store_true", help="only remove the instance images (no scoring)")
    a = p.parse_args()
    out = Path(a.out).resolve()
    preds_file = out / "preds.json"
    if not preds_file.exists():
        print(f"ERROR: {preds_file} missing (no instance finished)", file=sys.stderr)
        return 1
    preds = json.loads(preds_file.read_text(encoding="utf-8"))
    if a.prune_only:
        prune(list(preds))
        return 0
    rows = [{"instance_id": k, "model_name_or_path": a.model, "model_patch": v.get("model_patch") or ""}
            for k, v in preds.items()]
    pred_jsonl = out / "predictions.jsonl"
    pred_jsonl.write_text("\n".join(json.dumps(r) for r in rows) + "\n", encoding="utf-8")
    from jllm_swe import score  # the same harness call as jllm-swe: Windows shim for `resource`, selected DOCKER_HOST

    run_id = f"{out.parent.name}-{out.name}"  # unique per batch: the harness names its images and logs after it
    code = score.run_harness(pred_jsonl, run_id, out, dataset=a.dataset, workers=a.workers, split=a.split,
                             ids=tuple(r["instance_id"] for r in rows))
    report = score.find_report(out, run_id)
    if code or report is None:
        print(f"ERROR: harness exited {code}, report {'found' if report else 'missing'}", file=sys.stderr)
        return 1
    resolved = set(report.get("resolved_ids") or [])
    tot = {"input": 0, "output": 0, "cache_read": 0, "cache_creation": 0}
    for r_ in rows:
        for k, v in tokens(out / r_["instance_id"] / f"{r_['instance_id']}.traj.json").items():
            tot[k] += v
    n = len(rows)
    all_tok = sum(tot.values())
    lines = [f"# {a.agent} run {run_id}", "", f"- Model: {a.model}", f"- Dataset: {a.dataset} ({a.split})",
             f"- Instances with a prediction: {n}", f"- Resolved: {len(resolved)}/{n} ({100 * len(resolved) / max(n, 1):.1f}%)",
             f"- Tokens: {all_tok} total, {all_tok // max(n, 1)} per instance ({tot})", "",
             "| Instance | Result |", "|---|---|"]
    lines += [f"| {r_['instance_id']} | {'resolved' if r_['instance_id'] in resolved else 'unresolved'} |" for r_ in rows]
    (out / "summary.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    print("\n".join(lines[:8]))
    return 0  # eval/index.md and eval/results.json are written only when the whole run is done (batch_total.py)


if __name__ == "__main__":
    sys.exit(main())
