# Replaces the GraalJS jars of lib-ext\ with the set of one edition, downloaded from Maven Central and verified.
# Usage: .\fetch-graaljs.ps1 community|oracle [-AcceptOracleTerms]
# Editions never mix: lib-ext\*.jar (but not the SQL drivers mysql-connector-j-* and postgresql-*, nor lib-ext\sql) is emptied first. A download whose SHA-256 differs from the manifest is deleted and
# the script fails (lib-ext is left as it was). The oracle set may declare terms (the manifest says so): read them,
# then pass -AcceptOracleTerms. JLLM_MAVEN_REPO overrides the repository URL.
param(
  [Parameter(Mandatory, Position = 0)][ValidateSet('community', 'oracle')][string]$Edition,
  [switch]$AcceptOracleTerms
)
$ErrorActionPreference = 'Stop'
# SHA-256 of a file, lower-case hex, through .NET: Get-FileHash lives in a module that Windows PowerShell cannot load when
# it is started from PowerShell 7 (PSModulePath then points at the PowerShell 7 modules)
function Get-Sha256([string]$file) {
  $sha = [Security.Cryptography.SHA256]::Create()
  $in = [IO.File]::OpenRead($ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($file))
  try { return ([BitConverter]::ToString($sha.ComputeHash($in)) -replace '-', '').ToLower() }
  finally { $in.Dispose(); $sha.Dispose() }
}
$ProgressPreference = 'SilentlyContinue'
[Net.ServicePointManager]::SecurityProtocol = [Net.ServicePointManager]::SecurityProtocol -bor [Net.SecurityProtocolType]::Tls12
Set-Location $PSScriptRoot
# Download with retries: a throttled (HTTP 429) or flaky repository gets up to 6 tries with a doubling pause,
# or the pause its Retry-After asks for
function Save-WithRetry([string]$uri, [string]$file) {
  for ($attempt = 1; ; $attempt++) {
    try {
      Invoke-WebRequest -UseBasicParsing -Uri $uri -OutFile $file
      return
    } catch {
      if ($attempt -ge 6) { throw }
      $wait = [math]::Pow(2, $attempt)
      $resp = $_.Exception.Response
      if ($resp -and $resp.Headers -and $resp.Headers['Retry-After'] -match '^\d+$') { $wait = [int]$resp.Headers['Retry-After'] }
      Write-Host "download of $uri failed ($($_.Exception.Message)), retrying in ${wait}s"
      Start-Sleep -Seconds $wait
    }
  }
}
$manifest = "lib-ext\manifests\graaljs-$Edition.manifest"
if (-not (Test-Path $manifest)) { throw "missing $manifest" }
$repo = if ($env:JLLM_MAVEN_REPO) { $env:JLLM_MAVEN_REPO } else { 'https://repo1.maven.org/maven2' }
$lines = @(Get-Content $manifest)
$terms = ($lines | Where-Object { $_ -like 'terms=*' } | ForEach-Object { $_.Substring(6) } | Select-Object -First 1)
if ($terms -and -not $AcceptOracleTerms) {
  [Console]::Error.WriteLine("the $Edition set declares terms you must accept: $terms")
  [Console]::Error.WriteLine('read them, then run again with -AcceptOracleTerms')
  exit 3
}
$stage = 'lib-ext\.download'
if (Test-Path $stage) { Remove-Item -Recurse -Force $stage }
New-Item -ItemType Directory -Force $stage | Out-Null
try {
  $n = 0
  foreach ($line in $lines) {
    if ($line -notmatch '^([0-9a-f]{64})\s+(\S+)$') { continue }
    $sum = $Matches[1]; $path = $Matches[2]
    $name = Split-Path $path -Leaf
    $file = Join-Path $stage $name
    $existing = Join-Path 'lib-ext' $name
    if ((Test-Path $existing) -and (Get-Sha256 $existing) -eq $sum) {
      Copy-Item $existing $file; $n++; continue # already here and verified: not downloaded again
    }
    Write-Host "fetching $name"
    Save-WithRetry "$repo/$path" $file
    if ((Get-Sha256 $file) -ne $sum) {
      Remove-Item -Force $file
      throw "SHA-256 mismatch for ${path}: file deleted, nothing changed"
    }
    $n++
  }
  if ($n -eq 0) { throw "no jar listed in $manifest" }
  Get-ChildItem lib-ext -File | Where-Object { $_.Name -like '*.jar' -and $_.Name -notlike 'mysql-connector-j-*' -and $_.Name -notlike 'postgresql-*' -or $_.Name -like 'graaljs*.manifest' } | Remove-Item -Force
  Move-Item "$stage\*.jar" lib-ext
  Copy-Item $manifest "lib-ext\graaljs-$Edition.manifest"
  $v = ($lines | Where-Object { $_ -like 'version=*' } | ForEach-Object { $_.Substring(8) } | Select-Object -First 1)
  Write-Host "GraalJS $Edition ${v}: $n jars in lib-ext"
} finally {
  if (Test-Path $stage) { Remove-Item -Recurse -Force $stage -ErrorAction SilentlyContinue }
}
