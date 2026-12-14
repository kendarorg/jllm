<#
.SYNOPSIS  Reference run: mini-SWE-agent (bash-only, public) on the same SWE-bench instances, scored with the same official harness as jllm-swe, so the two results are comparable. Runs in batches (default: --workers instances): each batch is agent + scoring + image pruning before the next starts, so the Docker disk holds only one batch of instance images.
.EXAMPLE   .\run-mini.ps1 --limit 1                                   # dry run
.EXAMPLE   .\run-mini.ps1 --model anthropic/claude-haiku-5-5 --workers 2
.EXAMPLE   .\run-mini.ps1 --resume results\mini\20261209-120000       # finish an interrupted run (same environment variables): batches with a summary.md are skipped
Options: --model M (litellm name, default anthropic/claude-haiku-5-5), --limit N (the first N instances, sorted by id),
--workers N (2), --dataset D (default MariusHobbhahn/swe-bench-verified-mini), --split S (test), --resume DIR,
--score-workers N (1), --no-score, --max-turns N (50), --memory M (2g), --cpus N (2), --batch-size N (default = --workers),
--no-prune-images (default: images are removed after scoring, or after the agent phase with --no-score).
Defaults match the jllm-swe run (50 turns, no cost cap, container 2g/2 CPUs); mini-SWE-agent keeps its own 60 s
per-command timeout (jllm: 1800 s per task). Docker: DOCKER_HOST, else the local daemon. Key from the environment
(ANTHROPIC_API_KEY), never from options.
#>
$ErrorActionPreference = 'Continue'
if (-not (Get-Command uv -ErrorAction SilentlyContinue)) { Write-Host 'ERROR: uv not found (https://docs.astral.sh/uv/)' -ForegroundColor Red; exit 1 }
$Here = Split-Path -Parent $PSScriptRoot
$o = @{ model = 'anthropic/claude-haiku-5-5'; limit = ''; workers = 2; dataset = 'MariusHobbhahn/swe-bench-verified-mini'; split = 'test'; resume = ''; sw = 1; score = $true; turns = 50; mem = '2g'; cpus = 2; prune = $true; size = 0 }
for ($i = 0; $i -lt $args.Count; $i++) {
    switch ($args[$i]) {
        '--model' { $o.model = $args[++$i] }
        '--limit' { $o.limit = $args[++$i] }
        '--workers' { $o.workers = $args[++$i] }
        '--dataset' { $o.dataset = $args[++$i] }
        '--split' { $o.split = $args[++$i] }
        '--resume' { $o.resume = $args[++$i] }
        '--score-workers' { $o.sw = $args[++$i] }
        '--no-score' { $o.score = $false }
        '--max-turns' { $o.turns = $args[++$i] }
        '--memory' { $o.mem = $args[++$i] }
        '--cpus' { $o.cpus = $args[++$i] }
        '--batch-size' { $o.size = [int]$args[++$i] }
        '--no-prune-images' { $o.prune = $false }
        default { Write-Host "ERROR: unknown option $($args[$i])" -ForegroundColor Red; exit 2 }
    }
}
if ($o.model.StartsWith('anthropic/') -and -not $env:ANTHROPIC_API_KEY) { Write-Host 'ERROR: ANTHROPIC_API_KEY not set' -ForegroundColor Red; exit 1 }
$Out = if ($o.resume) { $o.resume } else { Join-Path $Here ('..\results\mini\' + (Get-Date -Format 'yyyyMMdd-HHmmss')) }
New-Item -ItemType Directory -Force $Out | Out-Null
$Out = (Resolve-Path $Out).Path
$env:MSWEA_COST_TRACKING = 'ignore_errors'; $env:MSWEA_SILENT_STARTUP = '1'
# Overrides go through a YAML file: inline -c values lose their quotes in PowerShell and a list arrives as a string.
$ov = Join-Path $Out 'overrides.yaml'
@"
agent:
  step_limit: $($o.turns)
  cost_limit: 0
environment:
  run_args: ["--rm", "--memory=$($o.mem)", "--cpus=$($o.cpus)"]
"@ | Set-Content -Encoding utf8 $ov
Set-Location $Here
uv sync --quiet
$la = @(); if ($o.limit) { $la = @('--limit', $o.limit) }
$ids = @(uv run python scripts/list_ids.py --dataset $o.dataset --split $o.split @la | Where-Object { $_ })
if ($o.size -le 0) { $o.size = [int]$o.workers }  # a batch of exactly --workers instances keeps every worker busy
Write-Host "mini-SWE-agent: model=$($o.model) dataset=$($o.dataset) $($ids.Count) instances, batches of $($o.size), workers=$($o.workers) out=$Out"
$batches = @(); $fail = 0
for ($s = 0; $s -lt $ids.Count; $s += $o.size) {
    $n = [int]($s / $o.size) + 1
    $b = Join-Path $Out ('batch-{0:D2}' -f $n); $batches += $b
    if (Test-Path (Join-Path $b 'summary.md')) { Write-Host "=== $b done, skipped"; continue }
    $chunk = @($ids[$s..([Math]::Min($s + $o.size, $ids.Count) - 1)])
    $re = '^(' + ($chunk -join '|') + ')$'
    Write-Host "=== batch-$('{0:D2}' -f $n): $($chunk -join ' ')"
    New-Item -ItemType Directory -Force $b | Out-Null
    # Existing instances in the batch folder are skipped by mini-SWE-agent itself.
    uvx --from mini-swe-agent mini-extra swebench --subset $o.dataset --split $o.split --filter $re -c swebench.yaml -c $ov -m $o.model -w $o.workers -o $b
    if ($LASTEXITCODE) {
        Write-Host "WARN: $b agent phase failed, retrying once" -ForegroundColor Yellow
        uvx --from mini-swe-agent mini-extra swebench --subset $o.dataset --split $o.split --filter $re -c swebench.yaml -c $ov -m $o.model -w $o.workers -o $b
        if ($LASTEXITCODE) { $fail = 1; Write-Host "WARN: $b agent phase failed again (rerun with --resume $Out)" -ForegroundColor Yellow }
    }
    if ($o.score) {
        $pa = @(); if ($o.prune) { $pa = @('--prune') }
        uv run python scripts/mini_score.py --out $b --dataset $o.dataset --split $o.split --model $o.model --workers $o.sw @pa
        if ($LASTEXITCODE) {
            Write-Host "WARN: $b scoring failed, retrying once" -ForegroundColor Yellow
            uv run python scripts/mini_score.py --out $b --dataset $o.dataset --split $o.split --model $o.model --workers $o.sw @pa
            if ($LASTEXITCODE) { $fail = 1; Write-Host "WARN: $b scoring failed again (rerun with --resume $Out)" -ForegroundColor Yellow }
        }
    } elseif ($o.prune) {
        uv run python scripts/mini_score.py --out $b --dataset $o.dataset --model $o.model --prune-only
    }
}
if ($o.score) { uv run python scripts/batch_total.py --out (Join-Path $Out 'total.md') @batches; if ($LASTEXITCODE) { $fail = 1 } }
exit $fail
