# Runs the built web app (jllm-web\target) with the GraalJS set of .downloaded-libs\graal\<graalvm.version>\repo on the loader path.
# Needs dev\setup.ps1 first, then mvn -DskipTests package.
# Usage: dev\run-web.ps1 [config] [web arguments]. config is a folder of configs\: webSafe (default) or unsafe
# (development and testing only).
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$rest = @($args)
$cfg = 'webSafe'
if ($rest.Count -gt 0 -and -not "$($rest[0])".StartsWith('-')) { $cfg = "$($rest[0])"; $rest = @($rest | Select-Object -Skip 1) }
$cdir = Join-Path $root "configs\$cfg"
if (-not (Test-Path (Join-Path $cdir 'webauth'))) { throw "unknown configuration '$cfg' (see configs\: webSafe, unsafe)" }
$pom = Get-Content (Join-Path $root 'pom.xml') -Raw
$gver = ([regex]::Match($pom, '<graalvm.version>(.*?)</graalvm.version>')).Groups[1].Value
$dir = Join-Path $root ".downloaded-libs\graal\$gver"
if (-not (Test-Path (Join-Path $dir 'repo'))) { throw "GraalJS $gver is not set up: run dev\setup.ps1" }
$version = ([regex]::Match($pom, '<revision>(.*?)</revision>')).Groups[1].Value
$jar = Join-Path $root "jllm-web\target\jllm-web-$version.jar"
if (-not (Test-Path $jar)) { throw "missing ${jar}: run mvn -DskipTests package" }
$jars = @(Get-ChildItem (Join-Path $dir 'repo') -Recurse -Filter *.jar | Sort-Object FullName | ForEach-Object { $_.FullName })
$tmp = Join-Path $cdir 'tmp'
New-Item -ItemType Directory -Force $tmp | Out-Null
# the server writes into webauth and config (passwords, stored settings): it runs on a copy, made once, not on the tracked files
foreach ($d in 'webauth', 'config') {
  $src = Join-Path $cdir $d; $dst = Join-Path $tmp $d
  if ((Test-Path $src) -and -not (Test-Path $dst)) {
    if (Test-Path "$dst.part") { Remove-Item -Recurse -Force "$dst.part" }
    Copy-Item -Recurse $src "$dst.part"
    Move-Item "$dst.part" $dst
  }
}
$opts = @("--jllm.webauth-dir=$(Join-Path $tmp 'webauth')", "--jllm.chats-dir=$(Join-Path $tmp 'chats')")
if (Test-Path (Join-Path $cdir 'application.properties')) { $opts += "--spring.config.additional-location=file:$cdir\" }
if (Test-Path (Join-Path $tmp 'config')) { $opts += "--jllm.config-dir=$(Join-Path $tmp 'config')" }
if (Test-Path (Join-Path $cdir 'flows')) { $opts += "--jllm.flows-seed-dir=$(Join-Path $cdir 'flows')" }
$pd = Join-Path $root 'target\plugins'
if (Test-Path $pd) { $opts += "--jllm.plugin-dir=$pd" }
if ($cfg -eq 'unsafe') { [Console]::Error.WriteLine('WARNING: unsafe configuration: local shell with full host access, default passwords. Development and testing only.') }
Write-Host "GraalJS $gver from $dir, configuration $cfg"
if ($cfg -eq 'webSafe' -and -not $env:JLLM_TOKEN_KEY -and -not [Console]::IsInputRedirected) {
  $b = New-Object byte[] 32; [Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($b)
  $key = [Convert]::ToBase64String($b)
  Write-Host @"

NOTE: JLLM_TOKEN_KEY is not set. webSafe needs it to encrypt the stored OAuth tokens and does not start without it.
A new key was generated for this run only. To keep it, run this once and open a new terminal:

  [Environment]::SetEnvironmentVariable('JLLM_TOKEN_KEY', '$key', 'User')

Without the same key at the next start, the tokens stored in this run cannot be read.
The administrator password is written once to the startup log ("Generated password for administrator"): copy it.

"@
  Read-Host 'Press Enter to start with this key, Ctrl+C to stop' | Out-Null
  $env:JLLM_TOKEN_KEY = $key
}
Set-Location $tmp
& java "-Dloader.path=$($jars -join ',')" "-Djllm.graal.dir=$dir" -jar $jar @opts @rest
exit $LASTEXITCODE
