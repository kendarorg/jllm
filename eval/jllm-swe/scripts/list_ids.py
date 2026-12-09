"""Print the instance ids of a SWE-bench dataset, one per line, sorted (the same order for every runner)."""
import argparse

from datasets import load_dataset


def main() -> None:
    p = argparse.ArgumentParser()
    p.add_argument("--dataset", default="MariusHobbhahn/swe-bench-verified-mini")
    p.add_argument("--split", default="test")
    p.add_argument("--limit", type=int)
    a = p.parse_args()
    ids = sorted(r["instance_id"] for r in load_dataset(a.dataset, split=a.split))
    print("\n".join(ids[: a.limit] if a.limit else ids))


if __name__ == "__main__":
    main()
