# harness-bench run 20261215-092617

- Status: fake (not a benchmark result)
- Date: 2026-12-15T09:27:33
- Model: fake
- jllm commit: 4f979b78b2220eba748392f3dc012b3fd533a7fe-dirty
- Passed: 0/1 (0.0%)
- Duration: 1m 16s (wall clock, from run start to summary write)
- Cost: 0.0000 USD (0.0000 per task)
- Tokens: 1234 total, 1234 per task (input 1234, output 0, cache read 0, cache write 0)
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
| tasks | 1 |
| timeout | task |
| upstream | b8d89634c6f445fcc68ceb6744a59bef6cdf4863 |
| web | off |
| workers | 1 |
| xmx | 1g |

## Tasks

| Task | Result | Outcome | Turns | Cost USD | Duration s | Patch | Denied | Note |
|---|---|---|---|---|---|---|---|---|
| 002-monorepo-affected-build | fail | completed | 1 | 0.0000 | 0 |  | 0 |  |
