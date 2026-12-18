# Runs the built CLI (jllm-cli\target) with the GraalJS set of .downloaded-libs\graal\<graalvm.version>\repo on the class path.
# Needs scripts\setup\setup.ps1 first, then mvn -DskipTests package.
# Usage: scripts\run\run-cli.ps1 [config] [cli arguments]. config is a folder of samples\runConfigs\: cliSafe (default) or unsafe
# (development and testing only). The current directory is the project the agent works on.
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$rest = @($args)
$cfg = 'cliSafe'
if ($rest.Count -gt 0 -and -not "$($rest[0])".StartsWith('-')) { $cfg = "$($rest[0])"; $rest = @($rest | Select-Object -Skip 1) }
$settings = Join-Path $root "samples\runConfigs\$cfg\settings.json"
if (-not (Test-Path $settings)) { throw "unknown configuration '$cfg' (see samples\runConfigs\: cliSafe, unsafe)" }
$pom = Get-Content (Join-Path $root 'pom.xml') -Raw
$gver = ([regex]::Match($pom, '<graalvm.version>(.*?)</graalvm.version>')).Groups[1].Value
$dir = Join-Path $root ".downloaded-libs\graal\$gver"
if (-not (Test-Path (Join-Path $dir 'repo'))) { throw "GraalJS $gver is not set up: run scripts\setup\setup.ps1" }
$version = ([regex]::Match($pom, '<revision>(.*?)</revision>')).Groups[1].Value
$jar = Join-Path $root "jllm-cli\target\jllm-cli-$version.jar"
if (-not (Test-Path $jar)) { throw "missing ${jar}: run mvn -DskipTests package" }
$jars = @(Get-ChildItem (Join-Path $dir 'repo') -Recurse -Filter *.jar | Sort-Object FullName | ForEach-Object { $_.FullName })
$opts = @('--settings', $settings)
if ($cfg -eq 'cliSafe') { $opts += @('--mode', 'default', '--sandbox', 'docker') }
$pd = Join-Path $root 'target\plugins'
if (Test-Path $pd) { $opts += @('--plugin-dir', $pd) }
if ($cfg -eq 'unsafe') { [Console]::Error.WriteLine('WARNING: unsafe configuration: no sandbox, the model can read, change or destroy anything you can. Development and testing only.') }
Write-Host "GraalJS $gver from $dir, configuration $cfg"
& java "-Djllm.graal.dir=$dir" -cp ((@($jar) + $jars) -join ';') org.kendar.llm.cli.Main @opts @rest
exit $LASTEXITCODE
