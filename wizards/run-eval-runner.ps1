<#
.SYNOPSIS  Starts the jllm eval runner: a local web page to run jllm-eval, harness-bench and the SWE-bench runners and read their results.
.EXAMPLE   .\wizards\run-eval-runner.ps1                 # builds the runner when missing or older than its sources, opens the browser
.EXAMPLE   .\wizards\run-eval-runner.ps1 --rebuild       # build first in any case
.EXAMPLE   .\wizards\run-eval-runner.ps1 --port 8765 --no-browser
Needs a JDK 21+ (JAVA_HOME if it qualifies, else the usual install folders) and Maven for the build.
#>
$ErrorActionPreference = 'Stop'
$Module = Join-Path $PSScriptRoot 'jllm-eval-runner'
$Repo = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$Jar = Join-Path $Module 'target\jllm-eval-runner.jar'

function Find-JavaHome {
    $candidates = @()
    if ($env:JAVA_HOME) { $candidates += $env:JAVA_HOME }
    $roots = @("$HOME\.jdks", "$env:ProgramFiles\Java", "$env:ProgramFiles\Eclipse Adoptium",
               "$env:ProgramFiles\Amazon Corretto", "$env:ProgramFiles\Microsoft", "$env:ProgramFiles\Zulu")
    foreach ($r in $roots) {
        if (Test-Path $r) { $candidates += Get-ChildItem $r -Directory | ForEach-Object { $_.FullName } }
    }
    $best = $null; $bestVer = [int]::MaxValue
    foreach ($c in $candidates) {
        $release = Join-Path $c 'release'
        if (-not (Test-Path (Join-Path $c 'bin\javac.exe')) -or -not (Test-Path $release)) { continue }
        $m = Select-String -Path $release -Pattern '^JAVA_VERSION="(\d+)' | Select-Object -First 1
        if (-not $m) { continue }
        $ver = [int]$m.Matches[0].Groups[1].Value
        if ($ver -lt 21) { continue }
        if ($c -eq $env:JAVA_HOME) { return $c }
        if ($ver -lt $bestVer) { $best = $c; $bestVer = $ver }
    }
    return $best
}

# Pick up PATH entries added after this shell's parent process started (e.g. a fresh mvn or uv install).
$env:Path = (@([Environment]::GetEnvironmentVariable('Path', 'Machine'), [Environment]::GetEnvironmentVariable('Path', 'User'), $env:Path) |
    Where-Object { $_ }) -join ';'

$javaHome = Find-JavaHome
if (-not $javaHome) { Write-Host 'ERROR: no JDK 21+ found; set JAVA_HOME to one' -ForegroundColor Red; exit 1 }
$env:JAVA_HOME = $javaHome

$rest = @($args | Where-Object { $_ -ne '--rebuild' })
$stale = -not (Test-Path $Jar)
if (-not $stale) {
    $built = (Get-Item $Jar).LastWriteTime
    $stale = [bool](Get-ChildItem (Join-Path $Module 'src\main'), (Join-Path $Module 'pom.xml') -Recurse -File |
        Where-Object { $_.LastWriteTime -gt $built } | Select-Object -First 1)
}
if ($stale -or $args -contains '--rebuild') {
    if (-not (Get-Command mvn -ErrorAction SilentlyContinue)) { Write-Host 'ERROR: mvn not found in PATH' -ForegroundColor Red; exit 1 }
    Write-Host 'Building the eval runner...'
    Push-Location $Repo
    try {
        & mvn -q -B -Peval -pl wizards/jllm-eval-runner -am package -DskipTests
        if ($LASTEXITCODE) { Write-Host 'ERROR: build failed' -ForegroundColor Red; exit 1 }
    } finally { Pop-Location }
}
& (Join-Path $javaHome 'bin\java.exe') -jar $Jar --repo $Repo @rest
exit $LASTEXITCODE
