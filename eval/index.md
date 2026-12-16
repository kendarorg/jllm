# eval runs

One row per full run of every harness, newest first.

| Date | Harness | Run | Model | Status | Passed | Pass rate | Cost USD | Cost/task | Tokens | Tokens/task | Commit |
|---|---|---|---|---|---|---|---|---|---|---|---|
| 2026-12-16 | harness-bench | [20261215-160632](results/harness-bench/20261215-160632/summary.md) | openai/Qwen4-35B-A3B [opencode] | final | 27/71 | 38.0% | 0.00 | 0.0000 | 32.5M | 457.1k | ca87ca54a93f |
| 2026-12-15 | harness-bench | [20261215-114619](results/harness-bench/20261215-114619/summary.md) | openai/Qwen4-35B-A3B | final | 27/71 | 38.0% | 0.00 | 0.0000 | 15.1M | 212.2k | ac2dbfe4df3b |
| 2026-12-15 | harness-bench | [20261215-103021](results/harness-bench/20261215-103021/summary.md) | anthropic/claude-haiku-5-5 [mini] | final | 26/71 | 36.6% | 0.00 | 0.0000 | 6.1M | 85.8k | 812a7c2823ac |
| 2026-12-15 | harness-bench | [20261215-101208](results/harness-bench/20261215-101208/summary.md) | anthropic/claude-haiku-5-5 [opencode] | final | 28/71 | 39.4% | 0.00 | 0.0000 | 9.2M | 130.3k | 812a7c2823ac |
| 2026-12-15 | harness-bench | [20261215-101004](results/harness-bench/20261215-101004/summary.md) | anthropic/claude-haiku-5-5 [opencode] | final | 1/3 | 33.3% | 0.00 | 0.0000 | 376.9k | 125.6k | 812a7c2823ac |
| 2026-12-15 | harness-bench | [20261215-094542](results/harness-bench/20261215-094542/summary.md) | anthropic/claude-haiku-5-5 | final | 29/71 | 40.8% | 0.00 | 0.0000 | 8.5M | 119.2k | 812a7c2823ac |
| 2026-12-15 | harness-bench | [20261215-094304](results/harness-bench/20261215-094304/summary.md) | anthropic/claude-haiku-5-5 | final | 2/3 | 66.7% | 0.00 | 0.0000 | 357.5k | 119.2k | 4f979b78b222 |

## Notes

- 2026-12-09, SWE-bench Verified mini (50 tasks), Haiku 5.5: jllm and mini-swe-agent both resolved 36/50 (72%); mini used about 60% more tokens (187k vs 116k per task), mostly cache reads. With 50 tasks one task is 2 points (about ±12 points at 95%), so the two are a tie.
