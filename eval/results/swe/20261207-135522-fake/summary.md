# swe run 20261207-135522-fake

- Status: fake (not a benchmark result)
- Date: 2026-12-07T13:55:22
- Model: fake/gold
- jllm commit: a2d2f1fc9b2096fa195ab63e2ce3468e40e7916c
- Resolved: 1/1 (100.0%)
- Cost: 0.0000 USD (0.0000 per task)
- Over a cap (scored as failed): 0
- Not scored (errors): 0

## Parameters

| Parameter | Value |
|---|---|
| backend | container |
| container.cpus | 2.0 |
| container.memory | 4g |
| container.xmx | 1g |
| dataset | princeton-nlp/SWE-bench_Lite |
| fake | gold |
| instances | ['pallets__flask-4045'] |
| limits.max_run_cost_usd | None |
| limits.max_task_cost_usd | None |
| limits.max_turns | 50 |
| limits.timeout_sec | 1800 |
| model | None |
| network | none |
| provider | fake |
| sha256.jar | a94d10f33918bb473806e3538de1fa64445ffb94ebd35fef16cc10eab209925e |
| sha256.jre | 18f44fab9065217f3ba61d0eef8a7b5f3c3713aa7293001b0d4ac10ede3850f0 |
| sha256.jre_version | 21.0.13.1+2 |
| sha256.settings | a97d7cd34d700075674fa9f4f11a2c04fd37ad600eb2c67f39b522f594cf7944 |
| sha256.system_prompt | 4eedd4cc79b24760ff30413aad5320c21a47363b5accb3db21d2262d32051d43 |
| split | test |
| subagents | denied (task tool) |
| trials | 1 |
| workers | 1 |

## Tasks

| Task | Result | Outcome | Turns | Cost USD | Duration s | Patch | Denied | Note |
|---|---|---|---|---|---|---|---|---|
| pallets__flask-4045 | resolved | completed | 3 | 0.0000 | 1 | 1503 B / 1 files | 0 |  |
