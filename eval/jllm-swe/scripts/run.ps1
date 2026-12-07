<#
.SYNOPSIS  One command for a SWE-bench run of the jllm harness: checks, fetches instances, runs the agent, scores.
.EXAMPLE   .\run.ps1 -Ids pallets__flask-4045 -Provider anthropic -Model claude-haiku-5-5 -MaxTaskCost 1
.EXAMPLE   .\run.ps1 -Fake -Ids pallets__flask-4045 -NoScore      # no model: checks the plumbing only
Keys are read from the environment (ANTHROPIC_API_KEY, ...), never from parameters. Prices: PRICE_INPUT/PRICE_OUTPUT.
#>
param(
    [string[]]$Ids,
    [int]$Limit,
    [string]$Dataset = 'princeton-nlp/SWE-bench_Lite',
    [string]$Provider,
    [string]$Model,
    [string]$BaseUrl,
    [int]$MaxTurns = 50,
    [int]$Timeout = 1800,
    [double]$MaxTaskCost,
    [double]$MaxRunCost,
    [string]$RunId,
    [switch]$Fake,
    [switch]$NoScore
)
$ErrorActionPreference = 'Continue'  # native tools write to stderr; exit codes are checked explicitly
function Fail($m) { Write-Host "ERROR: $m" -ForegroundColor Red; exit 1 }
function Step($m) { Write-Host "== $m" -ForegroundColor Cyan }

$proj = Split-Path -Parent $PSScriptRoot
$root = (Resolve-Path (Join-Path $proj '..\..')).Path
Set-Location $proj

Step 'uv'
if (-not (Get-Command uv -ErrorAction SilentlyContinue)) { Fail 'uv not found (https://docs.astral.sh/uv/)' }
uv sync --extra score --quiet
if ($LASTEXITCODE) { Fail 'uv sync failed' }

Step 'java 21+'
$java = if ($env:JAVA_HOME -and (Test-Path "$env:JAVA_HOME\bin\java.exe")) { "$env:JAVA_HOME\bin\java.exe" } else { 'java' }
$ver = (& $java -version 2>&1 | Select-Object -First 1) -join ''
if ($ver -notmatch '"(\d+)') { Fail "java not found (set JAVA_HOME to a JDK 21+)" }
if ([int]$Matches[1] -lt 21) { Fail "Java $($Matches[1]) found, need 21+: set JAVA_HOME" }
$env:JAVA_HOME = Split-Path -Parent (Split-Path -Parent (Get-Command $java).Source)

Step 'jllm-cli jar'
$jar = uv run python -c "from jllm_eval_common.runinfo import find_jar; print(find_jar())" 2>$null
if ($LASTEXITCODE -or -not $jar) { Fail "no jar: build it with  mvn -pl jllm-cli -am package -DskipTests  (in $root) or set JLLM_CLI_JAR" }
Write-Host $jar

if (-not $NoScore -and -not $Fake) {
    Step 'docker'
    $dh = uv run python -m jllm_eval_common.dockerhost
    if ($LASTEXITCODE) { Fail 'no docker daemon reachable (DOCKER_HOST, Docker Desktop, tcp://localhost:2375)' }
    Write-Host $dh
}

if (-not $Fake -and -not $BaseUrl) {
    $keys = 'ANTHROPIC_API_KEY', 'OPENAI_API_KEY', 'GEMINI_API_KEY', 'GROK_API_KEY', 'QWEN_API_KEY'
    if (-not ($keys | Where-Object { [Environment]::GetEnvironmentVariable($_) })) {
        Fail "no API key in the environment ($($keys -join ', ')); use -Fake for a run without a model"
    }
}

if (-not $RunId) { $RunId = (Get-Date -Format 'yyyyMMdd-HHmmss') + $(if ($Fake) { '-fake' } else { '' }) }
$data = Join-Path $root "eval\results\swe\_data\$($Dataset -replace '[/\\]', '_')-$RunId.jsonl"

Step 'instances'
$f = @('--dataset', $Dataset, '--out', $data)
foreach ($i in $Ids) { $f += @('--id', $i) }
if ($Limit) { $f += @('--limit', $Limit) }
uv run python -m jllm_swe.fetch @f
if ($LASTEXITCODE) { Fail 'fetching instances failed' }

Step "agent run $RunId"
$a = @('--instances', $data, '--max-turns', $MaxTurns, '--timeout', $Timeout, '--run-id', $RunId)
if ($Fake) { $a += '--fake' }
if ($Provider) { $a += @('--provider', $Provider) }
if ($Model) { $a += @('--model', $Model) }
if ($BaseUrl) { $a += @('--base-url', $BaseUrl) }
if ($MaxTaskCost) { $a += @('--max-task-cost', $MaxTaskCost) }
if ($MaxRunCost) { $a += @('--max-run-cost', $MaxRunCost) }
uv run jllm-swe @a
if ($LASTEXITCODE) { Fail 'agent run failed' }
$runDir = Join-Path $root "eval\results\swe\$RunId"

if ($NoScore -or $Fake) { Write-Host "Not scored. Results: $runDir"; exit 0 }
Step 'scoring (official harness)'
uv run python -m jllm_swe.score $runDir --dataset $Dataset
if ($LASTEXITCODE) { Fail 'scoring failed' }
Write-Host "Done. Report: $runDir  (summary.md = run, *.json = official score)"
