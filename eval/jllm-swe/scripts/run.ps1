<#
.SYNOPSIS  One command for a SWE-bench run of the jllm harness: asks how much to run, runs the agent in the instance containers (never on the host), scores with the official harness.
.EXAMPLE   .\run.ps1 --fake                              # gold replay of 3 instances, scored: checks the plumbing
.EXAMPLE   .\run.ps1 --fake noop --limit 5               # empty patches: 0 resolved
.EXAMPLE   .\run.ps1 --provider anthropic --model claude-haiku-5-5 --network jllm-eval --limit 3
.EXAMPLE   .\run.ps1 --provider anthropic --model claude-haiku-5-5 --net open --limit 3   # internet reachable, not isolated
.EXAMPLE   .\run.ps1 --resume 20261207-101500            # finish an interrupted run
On a terminal without --limit/--id it asks (default 3 instances, 1 trial) and asks to confirm; without a terminal (or
with --yes) --limit or --id is required. Keys come from the environment (ANTHROPIC_API_KEY, ...), never from options.
All options: .\run.ps1 --help. Docker: DOCKER_HOST, else the local daemon.
#>
$ErrorActionPreference = 'Continue'  # native tools write to stderr; exit codes are checked explicitly
if (-not (Get-Command uv -ErrorAction SilentlyContinue)) { Write-Host 'ERROR: uv not found (https://docs.astral.sh/uv/)' -ForegroundColor Red; exit 1 }
Set-Location (Split-Path -Parent $PSScriptRoot)
uv sync --quiet
if ($LASTEXITCODE) { Write-Host 'ERROR: uv sync failed' -ForegroundColor Red; exit 1 }
uv run jllm-swe @args
exit $LASTEXITCODE
