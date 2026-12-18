<#
.SYNOPSIS  Starts the guided setup (jllm-setup) from the source checkout: a local browser wizard that writes the jllm configuration.
.EXAMPLE   .\wizards\run-setup.ps1                          # builds the setup when missing or older than its sources, opens the browser
.EXAMPLE   .\wizards\run-setup.ps1 --rebuild                # build first in any case
.EXAMPLE   .\wizards\run-setup.ps1 --no-browser --draft-dir C:\drafts
Needs a JDK 21+ (JAVA_HOME if it qualifies, else the usual install folders) and Maven for the build.
#>
$ErrorActionPreference = 'Stop'
$Module = Join-Path $PSScriptRoot 'jllm-setup'
$Repo = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path

function Find-Jar {
    Get-ChildItem (Join-Path $Module 'target') -Filter 'jllm-setup-*.jar' -File -ErrorAction SilentlyContinue |
        Where-Object { $_.Name -notlike '*-shaded.jar' } | Sort-Object LastWriteTime -Descending | Select-Object -First 1
}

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

$javaHome = Find-JavaHome
if (-not $javaHome) { Write-Host 'ERROR: no JDK 21+ found; set JAVA_HOME to one' -ForegroundColor Red; exit 1 }
$env:JAVA_HOME = $javaHome

$rest = @($args | Where-Object { $_ -ne '--rebuild' })
$jar = Find-Jar
$stale = -not $jar
if (-not $stale) {
    $stale = [bool](Get-ChildItem (Join-Path $Module 'src\main'), (Join-Path $Module 'pom.xml') -Recurse -File |
        Where-Object { $_.LastWriteTime -gt $jar.LastWriteTime } | Select-Object -First 1)
}
if ($stale -or $args -contains '--rebuild') {
    if (-not (Get-Command mvn -ErrorAction SilentlyContinue)) { Write-Host 'ERROR: mvn not found in PATH' -ForegroundColor Red; exit 1 }
    Write-Host 'Building the setup...'
    Push-Location $Repo
    try {
        & mvn -q -B -pl wizards/jllm-setup -am package -DskipTests
        if ($LASTEXITCODE) { Write-Host 'ERROR: build failed' -ForegroundColor Red; exit 1 }
    } finally { Pop-Location }
    $jar = Find-Jar
}
& (Join-Path $javaHome 'bin\java.exe') -jar $jar.FullName @rest
exit $LASTEXITCODE
