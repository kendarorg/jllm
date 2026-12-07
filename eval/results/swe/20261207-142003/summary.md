# swe run 20261207-142003

- Status: final
- Date: 2026-12-07T14:20:04
- Model: anthropic/claude-haiku-5-5
- jllm commit: a2d2f1fc9b2096fa195ab63e2ce3468e40e7916c-dirty
- Resolved: 2/3 (66.7%)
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
| fake | no |
| instances | ['astropy__astropy-12907', 'astropy__astropy-14182', 'astropy__astropy-14365'] |
| limits.max_run_cost_usd | None |
| limits.max_task_cost_usd | None |
| limits.max_turns | 50 |
| limits.timeout_sec | 1800 |
| model | claude-haiku-5-5 |
| network | model-endpoint-only |
| provider | anthropic |
| sha256.jar | a94d10f33918bb473806e3538de1fa64445ffb94ebd35fef16cc10eab209925e |
| sha256.jre | 18f44fab9065217f3ba61d0eef8a7b5f3c3713aa7293001b0d4ac10ede3850f0 |
| sha256.jre_version | 21.0.13.1+2 |
| sha256.settings | a97d7cd34d700075674fa9f4f11a2c04fd37ad600eb2c67f39b522f594cf7944 |
| sha256.system_prompt | 8118c3d911732a2b55a3f51260b389121b159d95c0930b195184a565b933e052 |
| split | test |
| subagents | denied (task tool) |
| trials | 1 |
| workers | 1 |

## Tasks

| Task | Result | Outcome | Turns | Cost USD | Duration s | Patch | Denied | Note |
|---|---|---|---|---|---|---|---|---|
| astropy__astropy-12907 | resolved | completed | 9 | 0.0000 | 22 | 1491 B / 2 files | 0 |  |
| astropy__astropy-14182 | unresolved | completed | 5 | 0.0000 | 27 | 798 B / 1 files | 0 |  |
| astropy__astropy-14365 | resolved | completed | 6 | 0.0000 | 13 | 1263 B / 1 files | 0 |  |
