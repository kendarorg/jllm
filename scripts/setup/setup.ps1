# One-time setup: downloads the GraalJS libraries into .downloaded-libs\graal\<graalvm.version>\ (git-ignored) and runs the first build.
# Usage: scripts\setup\setup.ps1 [-Edition community] [-AcceptLicense] [-NoBuild]
# - the version is graalvm.version of the root pom; run this again after it changes
# - default edition: commercial (Oracle GraalVM Free Terms and Conditions, asked y/N before any download).
#   -Edition community needs no terms (weaker isolation: no hard memory separation)
# - -AcceptLicense accepts the commercial terms silently; without it and without a terminal the script fails
# - -NoBuild skips "mvn -DskipTests install"
# The GraalJS libraries are not in the repository: when .downloaded-libs\graal\ holds them you downloaded them here and accepted the
# terms of the chosen edition.
param(
  [ValidateSet('community', 'commercial')][string]$Edition = 'commercial',
  [switch]$AcceptLicense,
  [switch]$NoBuild,
  [ValidateSet('mysql', 'postgres', 'all', 'none')][string]$Sql = 'all'
)
# -Sql: also downloads the JDBC drivers of the SQL store into .downloaded-libs\<db>\<version>\ (default all; SQLite is
# bundled): scripts\setup\fetch-sql-driver.ps1. MySQL is GPL with the FOSS exception: asked y/N unless -AcceptLicense.
$ErrorActionPreference = 'Stop'
# SHA-256 of a file, lower-case hex, through .NET: Get-FileHash lives in a module that Windows PowerShell cannot load when
# it is started from PowerShell 7 (PSModulePath then points at the PowerShell 7 modules)
function Get-Sha256([string]$file) {
  $sha = [Security.Cryptography.SHA256]::Create()
  $in = [IO.File]::OpenRead($ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($file))
  try { return ([BitConverter]::ToString($sha.ComputeHash($in)) -replace '-', '').ToLower() }
  finally { $in.Dispose(); $sha.Dispose() }
}
$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$version = ([regex]::Match((Get-Content (Join-Path $root 'pom.xml') -Raw), '<graalvm.version>(.*?)</graalvm.version>')).Groups[1].Value
if (-not $version) { throw "graalvm.version not found in $root\pom.xml" }
$ed = if ($Edition -eq 'community') { 'community' } else { 'oracle' }
if ($ed -eq 'oracle' -and -not $AcceptLicense) {
  Write-Host "GraalJS $version (Oracle GraalVM) is under the Oracle GraalVM Free Terms and Conditions:"
  Write-Host '  https://www.oracle.com/downloads/licenses/graal-free-license.html'
  if ([Console]::IsInputRedirected) { throw 'no terminal to ask on: read the terms and run again with -AcceptLicense' }
  $answer = Read-Host 'Do you accept these terms? [y/N]'
  if ($answer -notmatch '^(y|yes)$') { throw 'terms not accepted: nothing downloaded' }
}
$graal = Join-Path $root '.downloaded-libs/graal'
$target = Join-Path $graal $version
New-Item -ItemType Directory -Force $target | Out-Null
# true when $target already holds the set of this edition: manifest, gate pom and every listed jar with its SHA-256
function Test-GraalPresent {
  $manifest = Join-Path $target "graaljs-$ed.manifest"
  $gate = Join-Path $target "repo\org\kendar\llm\graal\jllm-graal-set\$version\jllm-graal-set-$version.pom"
  if (-not (Test-Path $manifest) -or -not (Test-Path $gate)) { return $false }
  $n = 0
  foreach ($line in (Get-Content $manifest)) {
    if ($line -notmatch '^([0-9a-f]{64})\s+(\S+)$') { continue }
    $jar = Join-Path (Join-Path $target 'repo') $Matches[2]
    if (-not (Test-Path $jar) -or (Get-Sha256 $jar) -ne $Matches[1]) { return $false }
    $n++
  }
  return $n -gt 0
}
if (Test-GraalPresent) {
  Write-Host "GraalJS $ed $version already in $(Join-Path $target 'repo') (SHA-256 checked): not downloaded again"
} else {
  & (Join-Path $root 'scripts\release\graaljs\resolve.ps1') -Edition $ed -Out $target -AcceptTerms -Repo (Join-Path $target 'repo') | Out-Host
}
# Maven caches a "not found" for the gate artifact (a restored .m2, or a build run before this setup) and does not
# retry until the update interval has elapsed: drop it so the repo just filled is read
$m2graal = Join-Path $HOME '.m2\repository\org\kendar\llm\graal'
if (Test-Path $m2graal) { Remove-Item -Recurse -Force $m2graal }
# other versions (and the old .downloaded-libs\graal\<version>\<edition> layout) are obsolete
Get-ChildItem $graal -Directory | Where-Object { $_.Name -ne $version } | ForEach-Object { Write-Host "removing old $($_.FullName)"; Remove-Item -Recurse -Force $_.FullName }
Get-ChildItem $target -Directory | Where-Object { $_.Name -ne 'repo' } | ForEach-Object { Write-Host "removing old $($_.FullName)"; Remove-Item -Recurse -Force $_.FullName }
if ($Sql -ne 'none') {
  $sqlArgs = @{ Which = $Sql }
  if ($AcceptLicense) { $sqlArgs.AcceptLicense = $true }
  & (Join-Path $root 'scripts\setup\fetch-sql-driver.ps1') @sqlArgs
}
if (-not $NoBuild) {
  Set-Location $root
  & mvn -DskipTests install
  exit $LASTEXITCODE
}
