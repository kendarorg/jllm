# harness-bench run 20261215-101004

- Status: final
- Date: 2026-12-15T10:11:50
- Model: anthropic/claude-haiku-5-5 [opencode]
- jllm commit: 812a7c2823ac0f76c934d9ca6ebf9bb15eedbd3c-dirty
- Passed: 1/3 (33.3%)
- Duration: 1m 47s (wall clock, from run start to summary write)
- Cost: 0.0000 USD (0.0000 per task)
- Tokens: 376946 total, 125648 per task (input 60, output 14255, cache read 320100, cache write 42531)
- Over a cap (scored as failed): 0
- Not scored (errors): 0

## Parameters

| Parameter | Value |
|---|---|
| agent | opencode |
| cpus | 2.0 |
| domain | Software Engineering |
| isolated | False |
| max_turns | 50 |
| memory | 4g |
| opencode_sha256 | 44fb9fb3de611c98ea42a1f5b5fc016952044f69afafd392b86f867b64291def |
| tasks | 3 |
| timeout | task |
| upstream | b8d89634c6f445fcc68ceb6744a59bef6cdf4863 |
| web | off |
| workers | 2 |
| xmx | 1g |

## Tasks

| Task | Result | Outcome | Turns | Cost USD | Duration s | Patch | Denied | Note |
|---|---|---|---|---|---|---|---|---|
| 002-monorepo-affected-build | pass | completed | 8 | 0.0000 | 0 |  | 0 |  |
| 005-repository-regression-bisect-repair | fail | completed | 10 | 0.0000 | 0 |  | 0 |  |
| 009-safe-archive-extraction | fail | completed | 9 | 0.0000 | 0 |  | 0 |  |
