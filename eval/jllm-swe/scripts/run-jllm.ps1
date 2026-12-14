<#
.SYNOPSIS  One command for a SWE-bench run of the jllm harness: runs the agent in the instance containers (never on the host), scores with the official harness. Built for small machines: by default the instances run in batches of --workers N instances (5 without --workers; --batch-size N overrides), each batch its own run, scored and pruned (--prune-images) before the next starts, so the Docker disk holds one batch of images.
.EXAMPLE   .\run-jllm.ps1 --fake                              # gold replay of 3 instances, scored: checks the plumbing
.EXAMPLE   .\run-jllm.ps1 --fake noop --limit 5               # empty patches: 0 resolved
.EXAMPLE   .\run-jllm.ps1 --provider anthropic --model claude-haiku-5-5 --net open --workers 4      # all instances, batches of 4 (= workers, every worker busy)
.EXAMPLE   .\run-jllm.ps1 --provider anthropic --model claude-haiku-5-5 --net open --limit 3        # the first 3 (sorted by id)
.EXAMPLE   .\run-jllm.ps1 --provider anthropic --model claude-haiku-5-5 --net open --batch-size 0   # one single run, no batching
.EXAMPLE   .\run-jllm.ps1 --resume 20261207-101500-b03        # finish one interrupted run (batches print their run id)
--fake, --id, --instances, --resume and --batch-size 0 run as one single run (no batching). Keys come from the environment
(ANTHROPIC_API_KEY, ...), never from options; set the same ones on a resume. All other options: .\run-jllm.ps1 --help.
Docker: DOCKER_HOST, else the local daemon.
#>
$ErrorActionPreference = 'Continue'  # native tools write to stderr; exit codes are checked explicitly
if (-not (Get-Command uv -ErrorAction SilentlyContinue)) { Write-Host 'ERROR: uv not found (https://docs.astral.sh/uv/)' -ForegroundColor Red; exit 1 }
Set-Location (Split-Path -Parent $PSScriptRoot)
uv sync --quiet
if ($LASTEXITCODE) { Write-Host 'ERROR: uv sync failed' -ForegroundColor Red; exit 1 }
$size = 5; $sizeSet = $false; $workers = 0; $limit = ''; $dataset = 'MariusHobbhahn/swe-bench-verified-mini'; $split = 'test'; $pass = @(); $single = $false
for ($i = 0; $i -lt $args.Count; $i++) {
    switch ($args[$i]) {
        '--batch-size' { $size = [int]$args[++$i]; $sizeSet = $true }
        '--workers' { $workers = [int]$args[++$i]; $pass += '--workers', $workers }
        '--limit' { $limit = $args[++$i] }   # applied here (the first N ids), not by jllm-swe
        '--dataset' { $dataset = $args[++$i]; $pass += '--dataset', $dataset }
        '--split' { $split = $args[++$i]; $pass += '--split', $split }
        { $_ -in '--fake', '--id', '--instances', '--resume', '--help', '-h' } { $single = $true; $pass += $args[$i] }
        default { $pass += $args[$i] }
    }
}
if (-not $sizeSet -and $workers -gt 0) { $size = $workers }  # a batch of exactly --workers instances keeps every worker busy
if ($single -or $size -eq 0) {
    $sp = $pass; if ($limit) { $sp += '--limit', $limit }
    uv run jllm-swe @sp
    exit $LASTEXITCODE
}
$la = @(); if ($limit) { $la = @('--limit', $limit) }
$ids = @(uv run python scripts/list_ids.py --dataset $dataset --split $split @la | Where-Object { $_ })
Write-Host "$($ids.Count) instances, batches of $size"
$stamp = Get-Date -Format 'yyyyMMdd-HHmmss'; $runs = @(); $fail = 0
for ($s = 0; $s -lt $ids.Count; $s += $size) {
    $chunk = @($ids[$s..([Math]::Min($s + $size, $ids.Count) - 1)])
    $n = [int]($s / $size) + 1
    $rid = "$stamp-b$('{0:D2}' -f $n)"
    $ia = @(); foreach ($id in $chunk) { $ia += '--id', $id }
    Write-Host "=== batch ${n}: $($chunk -join ' ')"
    uv run jllm-swe --run-id $rid --yes @ia @pass
    if ($LASTEXITCODE) {
        Write-Host "WARN: batch $rid did not finish, retrying once (resume)" -ForegroundColor Yellow
        uv run jllm-swe --resume $rid --yes @pass
        if ($LASTEXITCODE) { $fail = 1; Write-Host "WARN: batch $rid failed again: .\scripts\run-jllm.ps1 --resume $rid" -ForegroundColor Yellow }
    }
    $runs += "..\results\swe\$rid"
}
uv run python scripts/batch_total.py --out "..\results\swe\$stamp-total.md" @runs
exit $fail
