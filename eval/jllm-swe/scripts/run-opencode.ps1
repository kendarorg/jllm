<#
.SYNOPSIS  Reference run: opencode (public coding agent) on the same SWE-bench instances, inside the instance containers (never on the host), scored with the same official harness as run-jllm and run-mini, so the results are comparable. The model is any OpenAI-compatible endpoint (llama.cpp, vLLM, ...). Runs in batches (default: --workers instances): each batch is agent + scoring + image pruning before the next starts.
.EXAMPLE   .\run-opencode.ps1 --model Qwen4-35B-A3B --base-url http://192.168.1.126:8080/v1 --limit 1     # dry run
.EXAMPLE   .\run-opencode.ps1 --model Qwen4-35B-A3B --base-url http://192.168.1.126:8080/v1 --workers 3
.EXAMPLE   .\run-opencode.ps1 --resume results\opencode\20261215-090000 --model ... --base-url ...        # finish an interrupted run (same options and environment): batches with a summary.md are skipped
Options: --model M, --base-url URL (both required), --limit N (the first N instances, sorted by id), --workers N (2),
--dataset D (default MariusHobbhahn/swe-bench-verified-mini), --split S (test), --resume DIR, --score-workers N (1),
--no-score, --timeout SEC (7200 per task), --memory M (4g), --cpus N (2), --batch-size N (default = --workers),
--network NAME (bridge: the endpoint is on the LAN and opencode fetches its provider package), --context N (131072),
--max-output N (16384), --opencode-version V ("latest/download", or "download/vX.Y.Z" to pin),
--no-prune-images (default: images are removed after scoring, or after the agent phase with --no-score).
Profile: file and shell tools allowed, web and sub-agents denied (as the jllm profile), no updates, no sharing.
Docker: DOCKER_HOST, else the local daemon. A key, if the endpoint needs one, from the environment (OPENCODE_ENDPOINT_KEY).
#>
$ErrorActionPreference = 'Continue'
if (-not (Get-Command uv -ErrorAction SilentlyContinue)) { Write-Host 'ERROR: uv not found (https://docs.astral.sh/uv/)' -ForegroundColor Red; exit 1 }
$Here = Split-Path -Parent $PSScriptRoot
$o = @{ model = ''; url = ''; limit = ''; workers = 2; dataset = 'MariusHobbhahn/swe-bench-verified-mini'; split = 'test'; resume = ''; sw = 1; score = $true; timeout = 7200; mem = '4g'; cpus = 2; prune = $true; size = 0; net = 'bridge'; ctx = 131072; maxout = 16384; ver = 'latest/download' }
for ($i = 0; $i -lt $args.Count; $i++) {
    switch ($args[$i]) {
        '--model' { $o.model = $args[++$i] }
        '--base-url' { $o.url = $args[++$i] }
        '--limit' { $o.limit = $args[++$i] }
        '--workers' { $o.workers = $args[++$i] }
        '--dataset' { $o.dataset = $args[++$i] }
        '--split' { $o.split = $args[++$i] }
        '--resume' { $o.resume = $args[++$i] }
        '--score-workers' { $o.sw = $args[++$i] }
        '--no-score' { $o.score = $false }
        '--timeout' { $o.timeout = $args[++$i] }
        '--memory' { $o.mem = $args[++$i] }
        '--cpus' { $o.cpus = $args[++$i] }
        '--batch-size' { $o.size = [int]$args[++$i] }
        '--network' { $o.net = $args[++$i] }
        '--context' { $o.ctx = $args[++$i] }
        '--max-output' { $o.maxout = $args[++$i] }
        '--opencode-version' { $o.ver = $args[++$i] }
        '--no-prune-images' { $o.prune = $false }
        default { Write-Host "ERROR: unknown option $($args[$i])" -ForegroundColor Red; exit 2 }
    }
}
if (-not $o.model -or -not $o.url) { Write-Host 'ERROR: --model and --base-url are required' -ForegroundColor Red; exit 2 }
$Out = if ($o.resume) { $o.resume } else { Join-Path $Here ('..\results\opencode\' + (Get-Date -Format 'yyyyMMdd-HHmmss')) }
New-Item -ItemType Directory -Force $Out | Out-Null
$Out = (Resolve-Path $Out).Path
Set-Location $Here
uv sync --quiet
$env:DOCKER_HOST = (uv run python -m jllm_eval_common.dockerhost | Select-Object -First 1)
if ($LASTEXITCODE) { exit 1 }
$la = @(); if ($o.limit) { $la = @('--limit', $o.limit) }
$ids = @(uv run python scripts/list_ids.py --dataset $o.dataset --split $o.split @la | Where-Object { $_ })
if ($o.size -le 0) { $o.size = [int]$o.workers }  # a batch of exactly --workers instances keeps every worker busy
Write-Host "opencode: model=$($o.model) endpoint=$($o.url) dataset=$($o.dataset) $($ids.Count) instances, batches of $($o.size), workers=$($o.workers) out=$Out"
$batches = @(); $fail = 0
for ($s = 0; $s -lt $ids.Count; $s += $o.size) {
    $n = [int]($s / $o.size) + 1
    $b = Join-Path $Out ('batch-{0:D2}' -f $n); $batches += $b
    if (Test-Path (Join-Path $b 'summary.md')) { Write-Host "=== $b done, skipped"; continue }
    $chunk = @($ids[$s..([Math]::Min($s + $o.size, $ids.Count) - 1)])
    $ia = @(); foreach ($id in $chunk) { $ia += @('--id', $id) }
    Write-Host "=== batch-$('{0:D2}' -f $n): $($chunk -join ' ')"
    New-Item -ItemType Directory -Force $b | Out-Null
    # Instances already in the batch's preds.json are skipped by the runner itself.
    $agent = @('run', 'python', 'scripts/opencode_run.py', '--out', $b) + $ia + @('--dataset', $o.dataset, '--split', $o.split, '--model', $o.model, '--base-url', $o.url, '--workers', $o.workers, '--timeout', $o.timeout, '--memory', $o.mem, '--cpus', $o.cpus, '--network', $o.net, '--context', $o.ctx, '--max-output', $o.maxout, '--version', $o.ver)
    uv @agent
    if ($LASTEXITCODE) {
        Write-Host "WARN: $b agent phase failed, retrying once" -ForegroundColor Yellow
        uv @agent
        if ($LASTEXITCODE) { $fail = 1; Write-Host "WARN: $b agent phase failed again (rerun with --resume $Out)" -ForegroundColor Yellow }
    }
    if ($o.score) {
        $pa = @(); if ($o.prune) { $pa = @('--prune') }
        uv run python scripts/mini_score.py --out $b --dataset $o.dataset --split $o.split --model $o.model --agent opencode --workers $o.sw @pa
        if ($LASTEXITCODE) {
            Write-Host "WARN: $b scoring failed, retrying once" -ForegroundColor Yellow
            uv run python scripts/mini_score.py --out $b --dataset $o.dataset --split $o.split --model $o.model --agent opencode --workers $o.sw @pa
            if ($LASTEXITCODE) { $fail = 1; Write-Host "WARN: $b scoring failed again (rerun with --resume $Out)" -ForegroundColor Yellow }
        }
    } elseif ($o.prune) {
        uv run python scripts/mini_score.py --out $b --dataset $o.dataset --model $o.model --prune-only
    }
}
if ($o.score) { uv run python scripts/batch_total.py --out (Join-Path $Out 'total.md') @batches; if ($LASTEXITCODE) { $fail = 1 } }
exit $fail
