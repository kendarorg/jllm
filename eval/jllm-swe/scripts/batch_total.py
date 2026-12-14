"""Sum the "Resolved: x/y" lines of the summary.md files in the given run folders (jllm-swe and mini runs).

``batch_total.py [--out total.md] RUN_DIR...``: prints the total and, with ``--out``, also writes it as a markdown file,
with the errors and warnings found in the runs (non-completed outcomes, failed tool calls, WARN/ERROR lines of the
agent output, not-scored/over-cap/setup-error lines of the summaries).
"""
import json
import re
import sys
from collections import Counter
from pathlib import Path

LOG_LINE = re.compile(r"^\s*(WARN|WARNING|ERROR|SEVERE)\b[: ]*(.*)$")
SUMMARY_FLAGS = re.compile(r"^- (Not scored \(errors\)|Over a cap \(scored as failed\)): (\d+)")


def findings(run: Path) -> tuple[list[str], Counter[str]]:
    """(per-task problems, counted log lines) of one run folder."""
    problems: list[str] = []
    logs: Counter[str] = Counter()
    summary = run / "summary.md"
    if summary.exists():
        text = summary.read_text(encoding="utf-8")
        for line in text.splitlines():
            m = SUMMARY_FLAGS.match(line)
            if m and int(m[2]):
                problems.append(f"{run.name}: {m[1]} = {m[2]}")
            elif line.startswith("Setup errors:"):
                problems.append(f"{run.name}: {line}")
    for inst in sorted(run.glob("trial-*/instances/*")):
        result = inst / "jllm-result.json"
        if result.exists():
            try:
                data = json.loads(result.read_text(encoding="utf-8"))
            except ValueError:
                problems.append(f"{run.name} {inst.name}: unreadable jllm-result.json")
                data = {}
            if data.get("outcome") not in (None, "completed"):
                problems.append(f"{run.name} {inst.name}: outcome {data['outcome']}")
            bad = [t.get("name", "?") for t in data.get("toolCalls", []) if t.get("isError")]
            if bad:
                problems.append(f"{run.name} {inst.name}: {len(bad)} failed tool call(s) ({', '.join(sorted(set(bad)))})")
        else:
            problems.append(f"{run.name} {inst.name}: no jllm-result.json")
        out = inst / "cli-output.txt"
        if out.exists():
            for line in out.read_text(encoding="utf-8", errors="replace").splitlines():
                m = LOG_LINE.match(line)
                if m:
                    logs[f"{m[1]} {m[2].strip()}"] += 1
    return problems, logs


def main() -> int:
    args = sys.argv[1:]
    out = None
    if args[:1] == ["--out"]:
        out, args = Path(args[1]), args[2:]
    ok = n = 0
    missing = []
    rows = []
    problems: list[str] = []
    logs: Counter[str] = Counter()
    for d in args:
        f = Path(d) / "summary.md"
        m = re.search(r"Resolved: (\d+)/(\d+)", f.read_text(encoding="utf-8")) if f.exists() else None
        p, c = findings(Path(d))
        problems += p
        logs += c
        if m:
            ok += int(m[1])
            n += int(m[2])
            print(f"{Path(d).name}: {m[1]}/{m[2]}")
            rows.append(f"| {Path(d).name} | {m[1]}/{m[2]} |")
        else:
            missing.append(Path(d).name)
    total = f"TOTAL resolved: {ok}/{n}" + (f" ({100 * ok / n:.1f}%)" if n else "")
    print(total)
    if missing:
        print(f"no result (rerun or resume): {', '.join(missing)}")
    if out:
        lines = ["# Total of all batches", "", f"- {total}"]
        if missing:
            lines.append(f"- No result (rerun or resume): {', '.join(missing)}")
        lines += ["", "| Batch | Resolved |", "|---|---|", *rows, "", "## Errors and warnings", ""]
        lines += [f"- {p}" for p in problems] or ["- Errors: none"]
        lines += [f"- {c}x {line}" for line, c in logs.most_common()] or ["- Warnings: none"]
        out.write_text("\n".join(lines) + "\n", encoding="utf-8")
        print(f"written: {out}")
        if not missing and args:
            record(Path(args[0]))
    return 1 if missing else 0


def record(first: Path) -> None:
    """The whole run is done: its aggregate goes to the indexes and to eval/results.json (the only place they are written)."""
    from jllm_eval_common.mainindex import record_run

    first = first.resolve()
    if first.name.startswith("batch-"):  # mini: results/mini/<stamp>/batch-NN
        results, bench, stamp = first.parent.parent.parent, first.parent.parent.name, first.parent.name
    elif m := re.match(r"^(.+)-b\d+$", first.name):  # jllm: results/<bench>/<stamp>-bNN
        results, bench, stamp = first.parent.parent, first.parent.name, m[1]
    else:
        return
    print("recorded in eval/results.json and the indexes" if record_run(results, bench, stamp) else "nothing to record")


if __name__ == "__main__":
    sys.exit(main())
