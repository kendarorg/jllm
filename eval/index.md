# eval runs

One row per full run of every harness, newest first.

| Date | Harness | Run | Model | Status | Passed | Pass rate | Cost USD | Cost/task | Tokens | Tokens/task | Commit |
|---|---|---|---|---|---|---|---|---|---|---|---|
| 2026-12-09 | mini-swe-agent | [20261209-151037](results/mini/20261209-151037/batch-01/summary.md) (10 batches) | anthropic/claude-haiku-5-5 | final | 36/50 | 72.0% | - | - | 9.4M | 187.3k | - |
| 2026-12-09 | jllm | [20261209-133100](results/swe/20261209-133100-total.md) (10 batches) | anthropic/claude-haiku-5-5 | final | 36/50 | 72.0% | 0.24 | 0.0048 | 5.8M | 116.4k | 74ce4f9424b9, 6579141b1735, 6bbd2c62752e |

## Notes

- 2026-12-09, SWE-bench Verified mini (50 tasks), Haiku 5.5: jllm and mini-swe-agent both resolved 36/50 (72%); mini used about 60% more tokens (187k vs 116k per task), mostly cache reads. With 50 tasks one task is 2 points (about ±12 points at 95%), so the two are a tie.
