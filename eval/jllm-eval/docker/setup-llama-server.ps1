# eval/jllm-eval/docker/setup-llama-server.ps1
# Windows only: sets up two native llama-server instances (OpenAI API) that start at every boot and restart on crash,
# an alternative to the llama.cpp compose of this folder:
#   - chat       : router mode over -ModelsDir   -> http://localhost:<ChatPort>/v1
#   - embeddings : first .gguf in -EmbedDir      -> http://localhost:<EmbedPort>/v1
# Run in an elevated PowerShell:
#   powershell -ExecutionPolicy Bypass -File .\setup-llama-server.ps1 -LlamaDir <llama.cpp folder> -ModelsDir <dir> -EmbedDir <dir>
# WARNING: kills every running llama-server process. Do not run while an eval is in progress.
param(
    [Parameter(Mandatory = $true)][string]$LlamaDir,
    [Parameter(Mandatory = $true)][string]$ModelsDir,
    [Parameter(Mandatory = $true)][string]$EmbedDir,
    [int]$ChatPort = 8080,
    [int]$EmbedPort = 8081,
    [int]$Context = 524288,   # 4 slots x 131072 (128K per agent)
    [int]$Parallel = 4,
    [int]$EmbedCtx = 8192,
    [int]$KeepLogs = 5
)

$ErrorActionPreference = 'Stop'

$Exe        = Join-Path $LlamaDir 'llama-server.exe'

# ---- Checks ----
$isAdmin = ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
if (-not $isAdmin) { throw 'Run this script from an elevated (Administrator) PowerShell.' }
if (-not (Test-Path $Exe))       { throw "llama-server.exe not found in $LlamaDir" }
if (-not (Test-Path $ModelsDir)) { throw "Models folder not found: $ModelsDir" }
if (-not (Test-Path $EmbedDir))  { throw "Embeddings folder not found: $EmbedDir" }

if (-not (Get-ChildItem $ModelsDir -Filter *.gguf -Recurse -ErrorAction SilentlyContinue)) {
    Write-Warning "No .gguf files found in $ModelsDir (chat server will start, but has nothing to load)."
}
$EmbedModel = Get-ChildItem $EmbedDir -Filter *.gguf -Recurse -ErrorAction SilentlyContinue | Select-Object -First 1
if (-not $EmbedModel) { throw "No .gguf embedding model found in $EmbedDir" }
Write-Host "[ok] Embedding model: $($EmbedModel.Name)"

# ---- Power: never sleep, hibernate, spin down disks or power down the NIC ----
powercfg /setactive SCHEME_MIN | Out-Null
powercfg /change standby-timeout-ac 0
powercfg /change hibernate-timeout-ac 0
powercfg /change disk-timeout-ac 0
powercfg /hibernate off
Get-NetAdapter -Physical -ErrorAction SilentlyContinue | ForEach-Object {
    Disable-NetAdapterPowerManagement -Name $_.Name -ErrorAction SilentlyContinue
}
Write-Host '[ok] Power plan: high performance, no sleep/hibernate, NIC power management off'

# ---- Cleanup: old tasks, processes, firewall rules ----
Get-ScheduledTask -ErrorAction SilentlyContinue | Where-Object { $_.TaskName -like '*llama*' } | ForEach-Object {
    Stop-ScheduledTask -TaskName $_.TaskName -TaskPath $_.TaskPath -ErrorAction SilentlyContinue
    Unregister-ScheduledTask -TaskName $_.TaskName -TaskPath $_.TaskPath -Confirm:$false
    Write-Host "[ok] Removed old task '$($_.TaskPath)$($_.TaskName)'"
}
# The restart loop lives in a cmd.exe wrapper; stop wrappers first so they do not respawn the server.
Get-CimInstance Win32_Process -Filter "Name='cmd.exe'" -ErrorAction SilentlyContinue |
    Where-Object { $_.CommandLine -like '*start-chat.bat*' -or $_.CommandLine -like '*start-embed.bat*' } |
    ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
Get-Process llama-server -ErrorAction SilentlyContinue | Stop-Process -Force
Get-NetFirewallRule -ErrorAction SilentlyContinue | Where-Object { $_.DisplayName -like '*llama*' } | Remove-NetFirewallRule

# ---- Logs: rotate instead of delete, keep the last $KeepLogs ----
$stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
foreach ($n in 'chat', 'embed', 'server') {
    $f = Join-Path $LlamaDir "$n.log"
    if (Test-Path $f) { Move-Item $f "$f.$stamp.old" -Force }
}
Get-ChildItem $LlamaDir -Filter '*.log.*.old' -ErrorAction SilentlyContinue |
    Sort-Object LastWriteTime -Descending | Select-Object -Skip $KeepLogs | Remove-Item -Force

# ---- Helper: write a restart-loop .bat, register a boot task, open the firewall port ----
function Install-LlamaService {
    param([string]$Name, [string]$ServerArgs, [int]$Port, [int]$DelaySec)

    $bat = Join-Path $LlamaDir "start-$Name.bat"
    $log = Join-Path $LlamaDir "$Name.log"
    Set-Content -Path $bat -Encoding ASCII -Value @"
@echo off
cd /d "$LlamaDir"
:loop
echo [%date% %time%] starting >> "$log"
"$Exe" $ServerArgs --host 0.0.0.0 --port $Port >> "$log" 2>&1
echo [%date% %time%] exited with code %errorlevel%, restarting in 10 s >> "$log"
timeout /t 10 /nobreak >nul
goto loop
"@

    $trigger = New-ScheduledTaskTrigger -AtStartup
    $trigger.Delay = "PT${DelaySec}S"
    Register-ScheduledTask -TaskName "llama-$Name" -Trigger $trigger `
        -Action    (New-ScheduledTaskAction -Execute 'cmd.exe' -Argument "/c `"$bat`"") `
        -Principal (New-ScheduledTaskPrincipal -UserId 'SYSTEM' -LogonType ServiceAccount -RunLevel Highest) `
        -Settings  (New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -StartWhenAvailable `
                    -MultipleInstances IgnoreNew `
                    -ExecutionTimeLimit ([TimeSpan]::Zero) -RestartCount 999 -RestartInterval (New-TimeSpan -Minutes 1)) | Out-Null

    New-NetFirewallRule -DisplayName "llama-$Name" -Direction Inbound -Action Allow -Protocol TCP -LocalPort $Port `
        -RemoteAddress LocalSubnet -Profile Any | Out-Null
    Write-Host "[ok] llama-$Name : $bat  (task + firewall port $Port, local subnet only)"
}

# ---- 1. Chat server (router mode) ----
# Verify --models-max exists in your build: llama-server --help
Install-LlamaService -Name 'chat' -Port $ChatPort -DelaySec 30 -ServerArgs `
    "--models-dir `"$ModelsDir`" --models-max 1 --metrics -ngl 999 -fa on -c $Context --parallel $Parallel --cache-type-k q8_0 --cache-type-v q8_0"

# ---- 2. Embedding server ----
Install-LlamaService -Name 'embed' -Port $EmbedPort -DelaySec 40 -ServerArgs `
    "-m `"$($EmbedModel.FullName)`" --metrics --embeddings --pooling mean -c $EmbedCtx -ub $EmbedCtx -ngl 999"

# ---- Start both and test ----
Start-ScheduledTask -TaskName 'llama-chat'
Start-ScheduledTask -TaskName 'llama-embed'
Write-Host "[..] Starting servers (up to 5 min)..."

function Wait-Url([string]$Url) {
    for ($i = 0; $i -lt 150; $i++) {
        Start-Sleep -Seconds 2
        try { return Invoke-RestMethod -Uri $Url -TimeoutSec 3 } catch { }
    }
    return $null
}

$chat = Wait-Url "http://localhost:$ChatPort/v1/models"
if ($chat) {
    Write-Host "[ok] Chat server up: http://localhost:$ChatPort/v1" -ForegroundColor Green
    $chat.data | ForEach-Object { Write-Host "     - $($_.id)" }

    # Warm-up: force the model to load now so the first client request does not time out.
    $m = $chat.data[0].id
    Write-Host "[..] Loading model '$m' (warm-up request)..."
    try {
        $body = @{ model = $m; max_tokens = 1; messages = @(@{ role = 'user'; content = 'hi' }) } | ConvertTo-Json -Depth 5
        Invoke-RestMethod "http://localhost:$ChatPort/v1/chat/completions" -Method Post -ContentType 'application/json' -TimeoutSec 900 -Body $body | Out-Null
        Write-Host "[ok] Model loaded" -ForegroundColor Green
    } catch { Write-Warning "Warm-up failed: $_" }
} else { Write-Warning "Chat server not responding. Log: $LlamaDir\chat.log" }

$emb = Wait-Url "http://localhost:$EmbedPort/v1/models"
if ($emb) {
    try {
        $body = @{ model = 'embed'; input = 'search_query: hello' } | ConvertTo-Json
        $r = Invoke-RestMethod "http://localhost:$EmbedPort/v1/embeddings" -Method Post -ContentType 'application/json' -Body $body
        Write-Host "[ok] Embedding server up: http://localhost:$EmbedPort/v1  (vector size $($r.data[0].embedding.Count))" -ForegroundColor Green
    } catch { Write-Warning "Embedding server up but test request failed: $_" }
} else { Write-Warning "Embedding server not responding. Log: $LlamaDir\embed.log" }

foreach ($p in $ChatPort, $EmbedPort) {
    try { Invoke-WebRequest "http://localhost:$p/metrics" -UseBasicParsing -TimeoutSec 3 | Out-Null; Write-Host "[ok] Metrics: http://localhost:$p/metrics" -ForegroundColor Green }
    catch { Write-Warning "Metrics on port $p not available yet (router: use /metrics?model=<id>)" }
}
