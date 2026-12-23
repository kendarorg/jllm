# harness-bench run 20261215-094304

- Status: final
- Date: 2026-12-15T09:44:24
- Model: anthropic/claude-haiku-5-5
- jllm commit: 4f979b78b2220eba748392f3dc012b3fd533a7fe-dirty
- Passed: 2/3 (66.7%)
- Duration: 1m 20s (wall clock, from run start to summary write)
- Cost: 0.0000 USD (0.0000 per task)
- Tokens: 357511 total, 119170 per task (input 60, output 26308, cache read 280793, cache write 50350)
- Over a cap (scored as failed): 0
- Not scored (errors): 0

## Parameters

| Parameter | Value |
|---|---|
| cpus | 2.0 |
| domain | Software Engineering |
| isolated | False |
| max_turns | 50 |
| memory | 4g |
| tasks | 3 |
| timeout | task |
| upstream | b8d89634c6f445fcc68ceb6744a59bef6cdf4863 |
| web | off |
| workers | 2 |
| xmx | 1g |

## Tasks

| Task | Result | Outcome | Turns | Cost USD | Duration s | Patch | Denied | Note |
|---|---|---|---|---|---|---|---|---|
| 002-monorepo-affected-build | pass | completed | 8 | 0.0000 | 48 |  | 0 |  |
| 005-repository-regression-bisect-repair | fail | completed | 8 | 0.0000 | 20 |  | 0 |  |
| 009-safe-archive-extraction | pass | completed | 11 | 0.0000 | 50 |  | 0 |  |
